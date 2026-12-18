#!/data/data/com.termux/files/usr/bin/sh
# Stop admitting new proxy connections without interrupting existing streams.
set -eu
umask 077
ZH_HOME=${ZH_HOME:-$HOME}
ZH_DIR="$ZH_HOME/.zh"
mkdir -p "$ZH_DIR"
case "${1:-}" in
    pause) : >"$ZH_DIR/paused.flag" ;;
    resume) rm -f "$ZH_DIR/paused.flag" ;;
    strict-on) : >"$ZH_DIR/strict_proxy.flag" ;;
    strict-off) rm -f "$ZH_DIR/strict_proxy.flag" ;;
    direct|warp)
        rm -f "$ZH_DIR/route-proof.json"
        printf '{"mode":"%s"}\n' "$1" >"$ZH_DIR/egress_mode.json.new"
        mv "$ZH_DIR/egress_mode.json.new" "$ZH_DIR/egress_mode.json"
        ;;
    invalidate-proof) rm -f "$ZH_DIR/route-proof.json" ;;
    *) printf '%s\n' 'Usage: control.sh pause|resume|strict-on|strict-off|direct|warp|invalidate-proof' >&2; exit 2 ;;
esac
