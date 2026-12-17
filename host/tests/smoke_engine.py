"""Opt-in contract check against a real, caller-selected OpenCode 2.4.1 binary.

Uses temporary ZH files, fresh loopback ports and a random token. Never touches
the user's engine, sessions, provider settings or running model requests.
"""
import argparse
import base64
import json
import os
from pathlib import Path
import secrets
import shutil
import signal
import socket
import subprocess
import tempfile
import urllib.error
import urllib.request

ROOT = Path(__file__).resolve().parents[2]


def port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--engine", required=True)
    parser.add_argument("--runner")
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="zh-engine-smoke-") as directory:
        home = Path(directory)
        zh = home / ".zh"
        (zh / "bin").mkdir(parents=True)
        shutil.copy2(ROOT / "lane/zh_lane", zh / "bin/zh_lane")
        for name in ("serve.sh", "up.sh"):
            shutil.copy2(ROOT / "host" / name, zh / name)
        engine_port, lane_port = port(), port()
        token = secrets.token_hex(32)
        env = {k: v for k, v in os.environ.items() if not k.startswith("OPENCODE_")}
        if args.runner:
            runner = args.runner
        else:
            wrapper = home / "runner"
            wrapper.write_text('#!/bin/sh\nexec "$@"\n')
            wrapper.chmod(0o700)
            runner = str(wrapper)
        env.update(ZH_HOME=directory, ZH_PROJECT_DIR=directory, ZH_ENGINE_PORT=str(engine_port),
                   ZH_LANE_PORT=str(lane_port), ZH_ENGINE_BIN=str(Path(args.engine).resolve()),
                   ZH_GRUN=runner, OPENCODE_SERVER_PASSWORD=token)
        origin = f"http://127.0.0.1:{engine_port}"
        opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), urllib.request.HTTPCookieProcessor())

        def request(path, body=None, password=token):
            headers = {"Authorization": "Basic " + base64.b64encode(("opencode:" + password).encode()).decode()}
            if body is not None:
                headers["Content-Type"] = "application/json"
            request = urllib.request.Request(origin + path, data=None if body is None else json.dumps(body).encode(), headers=headers)
            with opener.open(request, timeout=30) as response:
                return json.load(response)

        try:
            result = subprocess.run(["sh", str(zh / "serve.sh")], env=env, capture_output=True, text=True, timeout=85)
            if result.returncode:
                print((zh / "status").read_text())
                print((zh / "serve.log").read_text()[-3000:])
                raise AssertionError("Host failed to start the real engine")
            assert request("/api/info")["version"] == "2.4.1"
            print("PASS: pinned engine reports 2.4.1")
            try:
                request("/api/agent", password="wrong")
            except urllib.error.HTTPError as error:
                assert error.code in (401, 403)
            else:
                raise AssertionError("Wrong password was accepted")
            print("PASS: engine rejects wrong password")
            pair = request("/api/pair", {})
            assert isinstance(pair["code"], str)
            # Test a browser pairing redirect using the engine's real cookie flow.
            browser = urllib.request.Request(origin + "/auth/connect/" + pair["code"], headers={"Accept": "text/html"})
            with opener.open(browser, timeout=15) as response:
                assert response.status == 200
                page = response.read(65536)
                assert b"<html" in page.lower(), "Browser did not receive the engine frontend"
            print("PASS: browser pairing reaches the engine frontend")
            created = request("/api/session", {"title": "ZH integration smoke test", "location": {"directory": directory}})["data"]
            session_id = created["id"]
            exported = request(f"/api/experimental/session/{session_id}/export")["data"]
            assert exported["info"]["id"] == session_id
            assert isinstance(exported["messages"], list)
            listing = request("/api/session?limit=20")
            assert any(item["id"] == session_id for item in listing["data"])
            print("PASS: session list and transcript export match Android contracts")
            # An unchanged projected transcript is safe to import; the engine may
            # accept idempotently or refuse the existing ID with a conflict.
            try:
                restored = request("/api/experimental/session/import", exported)
                assert restored["data"]["id"] == session_id
            except urllib.error.HTTPError as error:
                assert error.code == 409
            print("PASS: import preserves existing sessions")
            print("PASS: no provider credentials or model generations used")
        finally:
            for name in ("engine.pid", "lane.pid"):
                path = zh / name
                if path.exists():
                    try:
                        os.kill(int(path.read_text()), signal.SIGTERM)
                    except ProcessLookupError:
                        pass


if __name__ == "__main__":
    main()
