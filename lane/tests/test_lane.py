"""Real loopback sockets: parser, duplex stream, pause and admission limits."""
import contextlib
import json
import os
import random
from pathlib import Path
import socket
import socketserver
import subprocess
import tempfile
import threading
import time
import unittest

ROOT = Path(__file__).resolve().parents[1]


def free_port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def headers(sock):
    value = bytearray()
    while not value.endswith(b"\r\n\r\n"):
        part = sock.recv(1)
        if not part:
            break
        value.extend(part)
    return bytes(value)


class Echo(socketserver.BaseRequestHandler):
    def handle(self):
        while chunk := self.request.recv(65536):
            self.request.sendall(chunk)


class Origin(socketserver.ThreadingTCPServer):
    allow_reuse_address = True
    daemon_threads = True


class LaneTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.home = tempfile.TemporaryDirectory(prefix="zh-lane-test-")
        cls.control = Path(cls.home.name) / ".zh"
        cls.control.mkdir()
        cls.port = free_port()
        cls.origin = Origin(("127.0.0.1", 0), Echo)
        threading.Thread(target=cls.origin.serve_forever, daemon=True).start()
        cls.process = subprocess.Popen([str(ROOT / "zh_lane"), str(cls.port)],
                                       env={**os.environ, "ZH_HOME": cls.home.name},
                                       stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        deadline = time.monotonic() + 5
        while True:
            try:
                with cls.open():
                    break
            except ConnectionRefusedError:
                if time.monotonic() > deadline:
                    raise
                time.sleep(0.02)

    @classmethod
    def tearDownClass(cls):
        cls.process.terminate()
        cls.process.wait(timeout=5)
        cls.origin.shutdown()
        cls.origin.server_close()
        cls.home.cleanup()

    def tearDown(self):
        for name in ("paused.flag", "strict_proxy.flag", "egress_mode.json", "route-proof.json"):
            (self.control / name).unlink(missing_ok=True)

    @classmethod
    def open(cls):
        return socket.create_connection(("127.0.0.1", cls.port), timeout=8)

    def request(self, request):
        with self.open() as sock:
            sock.sendall(request)
            return headers(sock), sock.recv(65536)

    def tunnel(self, prefix=b""):
        sock = self.open()
        port = self.origin.server_address[1]
        sock.sendall(f"CONNECT 127.0.0.1:{port} HTTP/1.1\r\nHost: test\r\n\r\n".encode() + prefix)
        self.assertIn(b"200 Connection Established", headers(sock))
        return sock

    def test_status_identity_and_no_invented_proof(self):
        head, body = self.request(b"GET /__zh/status HTTP/1.1\r\n\r\n")
        self.assertIn(b"200 OK", head)
        status = json.loads(body)
        self.assertEqual(status["name"], "zh_lane")
        self.assertFalse(status["tunnel_verified"])
        self.assertEqual(status["capacity"], 64)

    def test_status_exposes_only_fresh_bound_proof(self):
        import time as _time
        now = int(_time.time())
        (self.control / "egress_mode.json").write_text('{"mode":"warp"}')
        proof_path = self.control / "route-proof.json"
        proof_path.write_text(
            f'{{"verified":true,"checked_at":{now},"ip":"2606:4700:110::9","source":"fd01:0000::1"}}'
        )
        _, body = self.request(b"GET /__zh/status HTTP/1.1\r\n\r\n")
        status = json.loads(body)
        self.assertTrue(status["tunnel_verified"])
        self.assertEqual(status["proof_at"], now)
        self.assertEqual(status["proof_source"], "fd01:0000::1")

        proof_path.write_text(
            f'{{"verified":true,"checked_at":{now - 300},"ip":"2606:4700:110::9","source":"fd01::1"}}'
        )
        _, body = self.request(b"GET /__zh/status HTTP/1.1\r\n\r\n")
        stale = json.loads(body)
        self.assertFalse(stale["tunnel_verified"])
        self.assertEqual(stale["proof_at"], 0)
        self.assertEqual(stale["proof_source"], "")

        proof_path.write_text(
            f'{{"verified":true,"checked_at":{now},"ip":"2606:4700:110::9","source":"not-ipv6"}}'
        )
        _, body = self.request(b"GET /__zh/status HTTP/1.1\r\n\r\n")
        self.assertFalse(json.loads(body)["tunnel_verified"])

        proof_path.write_text(
            f'{{"verified":true,"checked_at":{now},"ip":"2606:4700:110::9","source":"::::"}}'
        )
        _, body = self.request(b"GET /__zh/status HTTP/1.1\r\n\r\n")
        self.assertFalse(json.loads(body)["tunnel_verified"])

    def test_per_host_totals_are_counted_without_payloads(self):
        payload = b"private-prompt-payload" * 8
        with self.tunnel() as sock:
            sock.sendall(payload)
            received = bytearray()
            while len(received) < len(payload):
                received.extend(sock.recv(65536))
        self.assertEqual(bytes(received), payload)
        deadline = time.monotonic() + 3
        while True:
            _, body = self.request(b"GET /__zh/status HTTP/1.1\r\n\r\n")
            status = json.loads(body)
            host = status["hosts"].get("127.0.0.1")
            if host and host["connections"] >= 1 and host["bytes_up"] >= len(payload) and host["bytes_down"] >= len(payload):
                break
            if time.monotonic() > deadline:
                self.fail(f"per-host totals were not observed: {status['hosts']}")
            time.sleep(0.02)
        self.assertNotIn(payload.decode(), body.decode())
        before = host["errors"]

        closed_port = free_port()
        head, _ = self.request(f"CONNECT 127.0.0.1:{closed_port} HTTP/1.1\r\n\r\n".encode())
        self.assertIn(b"502", head)
        deadline = time.monotonic() + 3
        while True:
            _, body = self.request(b"GET /__zh/status HTTP/1.1\r\n\r\n")
            after = json.loads(body)["hosts"]["127.0.0.1"]
            if after["errors"] > before and after["connections"] > host["connections"]:
                break
            if time.monotonic() > deadline:
                self.fail(f"per-host error total was not observed: {after}")
            time.sleep(0.02)

    def test_host_progress_only_reads_owned_downloads(self):
        downloads = self.control / "downloads"
        downloads.mkdir(exist_ok=True)
        archive = downloads / "engine.part"
        archive.write_bytes(b"x" * 20)
        (self.control / "status").write_text(f"download|1|100|{archive}\n")
        _, body = self.request(b"GET /__zh/status HTTP/1.1\r\n\r\n")
        status = json.loads(body)
        self.assertEqual(status["host_stage"], "download")
        self.assertEqual(status["downloaded_bytes"], 20)
        self.assertEqual(status["download_total"], 100)
        (self.control / "status").write_text("download|1|100|/etc/passwd\n")
        _, body = self.request(b"GET /__zh/status HTTP/1.1\r\n\r\n")
        self.assertEqual(json.loads(body)["downloaded_bytes"], 0)

    def test_duplex_and_half_close(self):
        with self.tunnel() as sock:
            payload = bytes(range(256)) * 1024
            received = bytearray()
            sock.sendall(payload)
            sock.shutdown(socket.SHUT_WR)
            while chunk := sock.recv(65536):
                received.extend(chunk)
            self.assertEqual(received, payload)

    def test_connect_preserves_pipelined_payload(self):
        with self.tunnel(b"early TLS bytes") as sock:
            self.assertEqual(sock.recv(100), b"early TLS bytes")

    def test_pause_keeps_current_stream_and_blocks_new(self):
        with self.tunnel() as current:
            (self.control / "paused.flag").touch()
            head, _ = self.request(b"CONNECT 127.0.0.1:80 HTTP/1.1\r\n\r\n")
            self.assertIn(b"503", head)
            current.sendall(b"still streaming")
            self.assertEqual(current.recv(100), b"still streaming")
            head, _ = self.request(b"GET /__zh/status HTTP/1.1\r\n\r\n")
            self.assertIn(b"200", head)

    def test_invalid_authorities_fail_before_dns(self):
        for target in ("", "example.com", "example.com:0", "a:65536", "a:-1", "a:https",
                       "user@host:443", "host/path:443", "::1:443", "[::1]", "[bad]:443", "[::1]:443extra"):
            with self.subTest(target=target):
                head, _ = self.request(f"CONNECT {target} HTTP/1.1\r\n\r\n".encode())
                self.assertIn(b"400", head)

    def test_incomplete_and_oversized_headers(self):
        with self.open() as sock:
            sock.sendall(b"CONNECT 127.0.0.1:80 HTTP/1.1\r\n")
            sock.shutdown(socket.SHUT_WR)
            self.assertIn(b"400", headers(sock))
        head, _ = self.request(b"GET /__zh/status HTTP/1.1\r\nX: " + b"a" * 17000 + b"\r\n\r\n")
        self.assertIn(b"431", head)

    def test_strict_blocks_pinned_hosts_in_direct_mode(self):
        (self.control / "strict_proxy.flag").touch()
        for host in ("opencode.ai", "api.opencode.ai", "API.OPENCODE.COM."):
            head, _ = self.request(f"CONNECT {host}:443 HTTP/1.1\r\n\r\n".encode())
            self.assertIn(b"503", head)

    def test_unsupported_mode_never_silently_goes_direct(self):
        (self.control / "egress_mode.json").write_text('{"mode":"tor"}')
        head, _ = self.request(b"CONNECT 127.0.0.1:80 HTTP/1.1\r\n\r\n")
        self.assertIn(b"503", head)

    def test_fragmented_status_request_parses_across_reads(self):
        request = b"GET /__zh/status HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n"
        with self.open() as sock:
            for index, byte in enumerate(request):
                sock.sendall(bytes([byte]))
                if index % 8 == 7:
                    time.sleep(0.01)
            head = headers(sock)
            body = sock.recv(65536)
        self.assertIn(b"200 OK", head)
        self.assertEqual(json.loads(body)["name"], "zh_lane")

    def test_request_parser_fuzz_keeps_lane_alive(self):
        raw_iters = os.environ.get("ZH_LANE_FUZZ_ITERS", "120")
        try:
            iterations = int(raw_iters)
        except ValueError:
            self.fail(f"ZH_LANE_FUZZ_ITERS must be an integer, got {raw_iters!r}")
        self.assertGreaterEqual(iterations, 1)
        iterations = min(iterations, 5000)
        rng = random.Random(0x5A48)
        line_prefixes = [b"CONNECT ", b"GET ", b"POST ", b"HEAD ", b""]
        safe_targets = [
            b"/__zh/status",
            b"127.0.0.1:1",
            b"bad target",
            b"[::1]",
            b"a:0",
            b"x" * 600,
        ]
        versions = [b" HTTP/1.1", b" HTTP/1.0", b" HTTP/9.9", b""]
        for index in range(iterations):
            kind = index % 4
            if kind == 0:
                body = bytes(rng.randrange(256) for _ in range(rng.randint(0, 300)))
                raw = body + b"\r\n\r\n"
            elif kind == 1:
                first = rng.randrange(256)
                rest = bytes(rng.randrange(256) for _ in range(rng.randint(0, 80)))
                raw = bytes([first]) + rest + b"\r\n\r\n"
            elif kind == 2:
                line = rng.choice(line_prefixes) + rng.choice(safe_targets) + rng.choice(versions)
                extra = b" extra" if rng.random() < 0.4 else b""
                headers_blob = b"".join(
                    b"X-" + bytes(rng.randrange(33, 127) for _ in range(rng.randint(0, 12))) + b": v\r\n"
                    for _ in range(rng.randint(0, 4))
                )
                raw = line + extra + b"\r\n" + headers_blob + b"\r\n"
            else:
                raw = rng.choice([
                    b"GET /__zh/status HTTP/1.1\r\nHost: x\r\n\r\n",
                    b"POST /x HTTP/1.1\r\n\r\n",
                    b"CONNECT 127.0.0.1:1 HTTP/1.1\r\n\r\n",
                    b"\r\n\r\n",
                    b"GET\t/__zh/status\tHTTP/1.1\r\n\r\n",
                    b"CONNECT " + b"a" * 300 + b":443 HTTP/1.1\r\n\r\n",
                ])
            with self.open() as sock:
                sock.settimeout(4)
                try:
                    sock.sendall(raw)
                except OSError:
                    pass
                try:
                    response = headers(sock)
                except OSError as error:
                    self.fail(f"iteration {index} raw={raw[:60]!r} failed: {error}")
                self.assertTrue(
                    response.startswith(b"HTTP/1.1 "),
                    f"iteration {index} raw={raw[:60]!r} response={response[:80]!r}",
                )
                code = int(response.split(b" ", 2)[1])
                self.assertIn(code, {200, 400, 405, 431, 502, 503}, raw[:60])
        with self.open() as sock:
            sock.sendall(b"GET /__zh/status HTTP/1.1\r\n\r\n")
            head = headers(sock)
            body = sock.recv(65536)
        self.assertIn(b"200 OK", head)
        status = json.loads(body)
        self.assertEqual(status["name"], "zh_lane")
        self.assertTrue(status["ok"])

    def test_unsupported_method_and_invalid_version(self):
        head, _ = self.request(b"POST / HTTP/1.1\r\n\r\n")
        self.assertIn(b"405", head)
        head, _ = self.request(b"GET /__zh/status HTTP/9.0\r\n\r\n")
        self.assertIn(b"400", head)

    def test_z_admission_limit_and_slow_header_deadline(self):
        # Keep established CONNECTs open; these consume a slot until closed.
        with contextlib.ExitStack() as stack:
            for _ in range(64):
                stack.enter_context(self.tunnel())
            with self.open() as refused:
                self.assertIn(b"503", headers(refused))
        deadline = time.monotonic() + 3
        while True:
            with self.open() as slow:
                slow.sendall(b"G")
                head = headers(slow)
                if b"408" in head:
                    break
            if time.monotonic() > deadline:
                self.fail("Connection slots were not released")


if __name__ == "__main__":
    unittest.main(verbosity=2)
