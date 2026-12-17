#!/data/data/com.termux/files/usr/bin/python3
"""Verify that a trace request crossed the lane's tunnel-bound socket.

A Cloudflare `warp=on` field is not enough on its own: a host can already be
using WARP outside this app. The lane records the local IPv6 address it bound
to, so the proof must match the tunnel address from the imported config.
"""
import ipaddress
import json
import os
import pathlib
import sys
import time

MAX_AGE = 120
TARGET = "cloudflare.com:443"


def evaluate(trace, lane, expected, now=None):
    now = int(time.time() if now is None else now)
    rows = {}
    for line in str(trace)[:8192].splitlines():
        if "=" in line:
            key, value = line.split("=", 1)
            rows[key] = value
    verified = False
    address = ""
    expected_text = ""
    try:
        expected_ip = ipaddress.IPv6Address(str(expected))
        expected_text = str(expected_ip)
        egress = ipaddress.IPv6Address(rows.get("ip", ""))
        if not isinstance(lane, dict):
            source_ok = False
        else:
            try:
                source_ip = ipaddress.IPv6Address(str(lane.get("source", "")))
            except ValueError:
                source_ip = None
            source_ok = (
                source_ip == expected_ip
                and lane.get("target") == TARGET
                and type(lane.get("at")) is int
                and 0 <= now - lane["at"] <= MAX_AGE
            )
        verified = source_ok and rows.get("warp") in ("on", "plus") and egress.is_global
        if verified:
            address = str(egress)
    except ValueError:
        verified = False
    return {
        "verified": verified,
        "checked_at": now,
        "ip": address if verified else "",
        "source": expected_text if verified else "",
    }


def main():
    if len(sys.argv) != 5:
        raise SystemExit("usage: route_proof.py TRACE LANE_PROOF EXPECTED OUTPUT")
    trace_path, lane_path, expected, output = sys.argv[1:]
    try:
        trace = pathlib.Path(trace_path).read_text(errors="replace")
    except OSError:
        trace = ""
    try:
        lane = json.loads(pathlib.Path(lane_path).read_text())
    except (OSError, ValueError):
        lane = None
    proof = evaluate(trace, lane, expected)
    temporary = output + ".new"
    pathlib.Path(temporary).write_text(json.dumps(proof, separators=(",", ":")))
    os.replace(temporary, output)
    return 0 if proof["verified"] else 1


if __name__ == "__main__":
    sys.exit(main())
