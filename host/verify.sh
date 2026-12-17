#!/data/data/com.termux/files/usr/bin/sh
# Observe the same Termux -> CONNECT lane -> tunnel path used by the engine.
set -eu
umask 077
ZH_HOME=${ZH_HOME:-$HOME}
ZH_DIR="$ZH_HOME/.zh"
PORT=${ZH_LANE_PORT:-41989}
mkdir -p "$ZH_DIR"
exec 7>"$ZH_DIR/verify.lock"
flock -n 7 || exit 0
rm -f "$ZH_DIR/route-proof.json"
trace="$ZH_DIR/trace.tmp"
trap 'rm -f "$trace"' EXIT
curl --fail --silent --show-error --connect-timeout 10 --max-time 25 \
    --proxy "http://127.0.0.1:$PORT" --noproxy '' \
    https://cloudflare.com/cdn-cgi/trace -o "$trace" 2>/dev/null || : >"$trace"
python3 "$ZH_DIR/route_proof.py" "$trace" "$ZH_DIR/lane-proof.json" "${1:-}" "$ZH_DIR/route-proof.json" || true
