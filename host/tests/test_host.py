"""Exercise the real shell launcher with isolated files and local HTTP fixtures."""
import contextlib
import http.server
import json
import os
from pathlib import Path
import socket
import subprocess
import sys
import tempfile
import threading
import unittest

ROOT = Path(__file__).resolve().parents[2]
TOKEN = "12" * 32


def free_port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


class HostTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix="zh-host-test-")
        self.addCleanup(self.temp.cleanup)
        self.home = Path(self.temp.name)
        self.zh = self.home / ".zh"
        self.zh.mkdir()
        self.port = free_port()
        self.env = {**os.environ, "ZH_HOME": str(self.home), "ZH_ENGINE_PORT": str(self.port),
                    "OPENCODE_SERVER_PASSWORD": TOKEN}
        self.write(self.zh / "up.sh", 'printf started >"$ZH_HOME/.zh/lane-started"\n')
        self.engine = self.zh / "fake-engine"
        self.write(self.engine, f"#!{sys.executable}\n" + '''
import base64, http.server, json, os, pathlib, sys
root = pathlib.Path(os.environ["ZH_HOME"]) / ".zh"
(root / "engine-env.json").write_text(json.dumps({k:v for k,v in os.environ.items() if k.startswith(("XDG_", "HTTPS_PROXY", "NO_PROXY"))}))
class Handler(http.server.BaseHTTPRequestHandler):
    def log_message(self, *args): pass
    def do_GET(self):
        expected = "Basic " + base64.b64encode(("opencode:"+os.environ["OPENCODE_SERVER_PASSWORD"]).encode()).decode()
        code = 200 if self.headers.get("Authorization") == expected else 401
        self.send_response(code); self.end_headers(); self.wfile.write(b'{"version":"2.4.1"}')
http.server.HTTPServer(("127.0.0.1", int(sys.argv[sys.argv.index("--port")+1])), Handler).serve_forever()
''')
        self.grun = self.home / "grun"
        self.write(self.grun, '#!/bin/sh\nexec "$@"\n')
        self.env.update(ZH_ENGINE_BIN=str(self.engine), ZH_GRUN=str(self.grun))
        self.addCleanup(self.stop_engine)

    def write(self, path, body):
        path.write_text(body)
        path.chmod(0o700)

    def stop_engine(self):
        pid = self.zh / "engine.pid"
        if pid.exists():
            with contextlib.suppress(ProcessLookupError):
                os.kill(int(pid.read_text()), 15)

    def run_host(self):
        return subprocess.run(["sh", str(ROOT / "host/serve.sh")], env=self.env,
                              capture_output=True, text=True, timeout=15)

    def stage(self):
        return (self.zh / "status").read_text().split("|", 1)[0]

    @contextlib.contextmanager
    def response(self, code, body):
        class Handler(http.server.BaseHTTPRequestHandler):
            def log_message(self, *args): pass
            def do_GET(self):
                self.send_response(code)
                self.end_headers()
                self.wfile.write(body)
        server = http.server.ThreadingHTTPServer(("127.0.0.1", self.port), Handler)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        try:
            yield
        finally:
            server.shutdown()
            server.server_close()

    def test_start_authenticated_and_repeat_preserves_pid(self):
        self.assertEqual(self.run_host().returncode, 0)
        self.assertEqual(self.stage(), "ready")
        pid = (self.zh / "engine.pid").read_text()
        self.assertEqual(self.run_host().returncode, 0)
        self.assertEqual((self.zh / "engine.pid").read_text(), pid)
        env = json.loads((self.zh / "engine-env.json").read_text())
        self.assertEqual(env["HTTPS_PROXY"], "http://127.0.0.1:41989")
        self.assertEqual(env["XDG_DATA_HOME"], str(self.zh / "data"))
        self.assertEqual((self.zh / "server.pw").read_text(), TOKEN)
        self.assertEqual((self.zh / "server.pw").stat().st_mode & 0o777, 0o600)

    def test_auth_conflict_does_not_start_or_replace_anything(self):
        for code in (401, 403):
            with self.subTest(code=code), self.response(code, b"denied"):
                self.assertNotEqual(self.run_host().returncode, 0)
                self.assertEqual(self.stage(), "auth_conflict")
                self.assertFalse((self.zh / "engine.pid").exists())
                self.assertFalse((self.zh / "lane-started").exists())

    def test_html_or_wrong_version_is_never_ready(self):
        for body in (b"<html>login</html>", b'{"version":"1.0"}', b"{}"):
            with self.subTest(body=body), self.response(200, body):
                self.assertNotEqual(self.run_host().returncode, 0)
                self.assertEqual(self.stage(), "incompatible")

    def test_ready_engine_still_repairs_lane(self):
        with self.response(200, b'{"version":"2.4.1"}'):
            self.assertEqual(self.run_host().returncode, 0)
            self.assertTrue((self.zh / "lane-started").exists())
            self.assertEqual(self.stage(), "ready")

    def test_lane_failure_prevents_engine_launch(self):
        self.write(self.zh / "up.sh", "exit 1\n")
        self.assertNotEqual(self.run_host().returncode, 0)
        self.assertEqual(self.stage(), "lane_failed")
        self.assertFalse((self.zh / "engine.pid").exists())

    def test_engine_exit_is_failure(self):
        self.write(self.engine, "#!/bin/sh\nexit 2\n")
        self.assertNotEqual(self.run_host().returncode, 0)
        self.assertEqual(self.stage(), "engine_exited")

    def test_bad_device_token_is_rejected(self):
        self.env["OPENCODE_SERVER_PASSWORD"] = "placeholder;echo unsafe"
        self.assertNotEqual(self.run_host().returncode, 0)
        self.assertEqual(self.stage(), "password")

    def test_bootstrap_lock_cannot_be_stolen(self):
        process = subprocess.Popen(["flock", str(self.zh / "serve.lock"), "sh", "-c", "printf locked; read value"],
                                   stdin=subprocess.PIPE, stdout=subprocess.PIPE)
        try:
            self.assertEqual(process.stdout.read(6), b"locked")
            self.assertEqual(self.run_host().returncode, 0)
            self.assertFalse((self.zh / "engine.pid").exists())
        finally:
            process.communicate(input=b"done\n", timeout=5)

    def test_checksum_failure_never_installs_download(self):
        self.engine.unlink()
        tools = self.home / "tools"
        tools.mkdir()
        self.write(tools / "curl", '''#!/bin/sh
for arg in "$@"; do
    case "$arg" in *api/info) printf 000; exit 0;; esac
done
while [ "$#" -gt 0 ]; do
    if [ "$1" = -o ]; then shift; printf corrupt >"$1"; exit 0; fi
    shift
done
exit 1
''')
        self.write(tools / "uname", "#!/bin/sh\nprintf 'aarch64\\n'\n")
        self.env["PATH"] = str(tools) + os.pathsep + os.environ["PATH"]
        self.assertNotEqual(self.run_host().returncode, 0)
        self.assertEqual(self.stage(), "checksum_failed")
        self.assertFalse(self.engine.exists())

    def test_controls_are_bounded_and_preserve_existing_config(self):
        control = str(ROOT / "host/control.sh")
        for command in ("pause", "resume", "strict-on", "strict-off", "warp", "direct", "invalidate-proof"):
            self.assertEqual(subprocess.run(["sh", control, command], env=self.env, capture_output=True).returncode, 0)
        self.assertFalse((self.zh / "paused.flag").exists())
        self.assertEqual(json.loads((self.zh / "egress_mode.json").read_text()), {"mode": "direct"})
        self.assertEqual(subprocess.run(["sh", control, "invalid"], env=self.env, capture_output=True).returncode, 2)


if __name__ == "__main__":
    unittest.main(verbosity=2)
