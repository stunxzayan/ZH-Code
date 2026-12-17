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
    try:
        address = str(ipaddress.IPv6Address(rows.get("ip", "")))
        source_ok = (
            isinstance(lane, dict)
            and lane.get("target") == TARGET
            and lane.get("source") == expected
            and isinstance(lane.get("at"), int)
            and 0 <= now - lane["at"] <= MAX_AGE
        )
        verified = (
            source_ok
            and rows.get("warp") in ("on", "plus")
            and ipaddress.IPv6Address(address).is_global
        )
    except ValueError:
        verified = False
    return {
        "verified": verified,
        "checked_at": now,
        "ip": address if verified else "",
        "source": expected if verified else "",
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
