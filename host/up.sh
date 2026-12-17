#!/data/data/com.termux/files/usr/bin/sh
set -eu
umask 077
ZH_HOME=${ZH_HOME:-$HOME}
ZH_DIR="$ZH_HOME/.zh"
BIN="$ZH_DIR/bin/zh_lane"
PORT=${ZH_LANE_PORT:-41988}
mkdir -p "$ZH_DIR"
exec 8>"$ZH_DIR/lane.lock"
flock -n 8 || exit 0
lane_up() {
    env -u HTTPS_PROXY -u HTTP_PROXY -u https_proxy -u http_proxy -u ALL_PROXY -u all_proxy \
        curl --noproxy '*' --fail -s --max-time 2 "http://127.0.0.1:$PORT/__zh/status" |
        grep -q '"name":"zh_lane"'
}
lane_up && exit 0
[ -x "$BIN" ] || { printf '%s\n' 'No ZH lane binary; run the host installer.' >&2; exit 1; }
# No pkill, process scans, or downloading executable bytes from an arbitrary URL.
ZH_HOME="$ZH_HOME" setsid "$BIN" "$PORT" >>"$ZH_DIR/lane.log" 2>&1 </dev/null 8>&- &
printf '%s\n' "$!" >"$ZH_DIR/lane.pid"
i=0
while [ "$i" -lt 20 ]; do
    lane_up && exit 0
    i=$((i + 1))
    sleep 0.2
done
printf '%s\n' 'ZH lane failed its HTTP identity check.' >&2
exit 1
