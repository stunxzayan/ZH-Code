#!/bin/sh
# Smoke test for zh_lane: status route + a real CONNECT tunnel to a local HTTP server.
set -eu

HERE=$(cd "$(dirname "$0")/.." && pwd)
BIN="$HERE/zh_lane"
PORT=${ZH_TEST_PORT:-42988}
ORIGIN_PORT=${ZH_TEST_ORIGIN_PORT:-18080}

if [ ! -x "$BIN" ]; then
  echo "build zh_lane first: make -C $HERE" >&2
  exit 1
fi

cleanup() {
  [ -n "${LANE_PID:-}" ] && kill "$LANE_PID" 2>/dev/null || true
  [ -n "${ORIGIN_PID:-}" ] && kill "$ORIGIN_PID" 2>/dev/null || true
}
trap cleanup EXIT INT TERM

python3 -m http.server "$ORIGIN_PORT" --bind 127.0.0.1 >/dev/null 2>&1 &
ORIGIN_PID=$!
"$BIN" "$PORT" >/dev/null 2>&1 &
LANE_PID=$!

i=0
while [ $i -lt 20 ]; do
  if curl -s --max-time 2 "http://127.0.0.1:$PORT/__zh/status" >/dev/null 2>&1; then
    break
  fi
  i=$((i + 1))
  sleep 0.25
done

STATUS=$(curl -s --max-time 2 "http://127.0.0.1:$PORT/__zh/status")
echo "status: $STATUS"
echo "$STATUS" | grep -q '"ok":true'
echo "$STATUS" | grep -q '"name":"zh_lane"'

BODY=$(curl -s --max-time 5 -p --noproxy "" -x "http://127.0.0.1:$PORT" "http://127.0.0.1:$ORIGIN_PORT/" | head -c 200)
echo "$BODY" | grep -qi 'directory listing' || echo "$BODY" | grep -q '<!DOCTYPE'

# A request for a host that cannot resolve must fail with 502 from the lane.
if curl -s --max-time 5 -p --noproxy "" -x "http://127.0.0.1:$PORT" "http://nonexistent.invalid/" >/dev/null 2>&1; then
  echo "expected CONNECT to nonexistent host to fail" >&2
  exit 1
fi

echo "PASS"
