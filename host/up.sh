#!/data/data/com.termux/files/usr/bin/sh
# ZH Code - egress lane launcher.
#
# Keeps exactly one zh_lane process alive on 127.0.0.1:41988 inside Termux.
# Called from serve.sh, from the app's relay, and after boot; all three may
# race, so the lock is an atomic mkdir directory.
set -u

ZH_DIR="$HOME/.zh"
BIN="$HOME/zh_lane"
PORT="${ZH_LANE_PORT:-41988}"
LOCK="$ZH_DIR/lane.lock"
LOG="$ZH_DIR/lane.log"
SRC_URL="${ZH_LANE_URL:-}"

mkdir -p "$ZH_DIR" 2>/dev/null || exit 1

lane_up() {
    curl -s --max-time 3 -o /dev/null "http://127.0.0.1:$PORT/__zh/status" 2>/dev/null
}

# Already healthy: nothing to do.
lane_up && exit 0

# One launcher at a time. A lock older than 180 s is stale.
if ! mkdir "$LOCK" 2>/dev/null; then
    now=$(date +%s)
    mtime=$(stat -c %Y "$LOCK" 2>/dev/null || echo 0)
    if [ $((now - mtime)) -gt 180 ]; then
        rmdir "$LOCK" 2>/dev/null
        mkdir "$LOCK" 2>/dev/null || exit 0
    else
        exit 0
    fi
fi
trap 'rmdir "$LOCK" 2>/dev/null' EXIT INT TERM HUP

# Binary present: give a slow start a few chances before replacing anything.
if [ -x "$BIN" ] || [ -f "$BIN" ]; then
    chmod 700 "$BIN" 2>/dev/null
    lane_up && exit 0
    sleep 1
    lane_up && exit 0
    pkill -f 'zh_lane' 2>/dev/null
    sleep 1
    setsid "$BIN" "$PORT" >>"$LOG" 2>&1 </dev/null &
    sleep 2
    lane_up && exit 0
fi

# No usable binary. Fetch a replacement without deleting the old copy until
# the new file has been downloaded to a temporary path.
if [ -n "$SRC_URL" ]; then
    echo "zh_code: lane missing - downloading $(date +%T)" >>"$LOG"
    TMP="$BIN.new"
    curl -L --retry 3 --retry-all-errors --noproxy '*' -o "$TMP" "$SRC_URL" >>"$LOG" 2>&1
    if [ -s "$TMP" ]; then
        chmod 700 "$TMP" 2>/dev/null
        pkill -f 'zh_lane' 2>/dev/null
        sleep 1
        mv -f "$TMP" "$BIN"
        setsid "$BIN" "$PORT" >>"$LOG" 2>&1 </dev/null &
        sleep 2
        lane_up && exit 0
    else
        rm -f "$TMP"
    fi
fi

echo "zh_code: lane unavailable (build it with 'make' in lane/ and copy it to \$HOME/zh_lane)" >>"$LOG"
exit 1
