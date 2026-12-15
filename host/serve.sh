#!/data/data/com.termux/files/usr/bin/sh
# ZH Code - Termux host bootstrap for the phone-only engine.
#
# Starts (or leaves alone) an `opencode serve` on 127.0.0.1:4096 whose
# provider traffic goes through the ZH lane on 127.0.0.1:41988. Safe to run
# repeatedly: liveness is proved by an HTTP answer, never by `pgrep`.
set -u

export PATH=/data/data/com.termux/files/usr/bin:$PATH
export HOME="${HOME:-/data/data/com.termux/files/home}"
export TMPDIR=/data/data/com.termux/files/usr/tmp
export TMP="$TMPDIR"
export TEMP="$TMPDIR"

ZH_DIR="$HOME/.zh"
ENGINE_PORT=4096
LANE_PORT="${ZH_LANE_PORT:-41988}"
LANE_PROXY="http://127.0.0.1:$LANE_PORT"
LOG="$ZH_DIR/serve.log"
BIN="$HOME/.opencode/bin/opencode"
ENGINE_VERSION="${ZH_ENGINE_VERSION:-v2.4.1}"
ENGINE_URL="https://github.com/sst/opencode/releases/download/$ENGINE_VERSION/opencode-linux-arm64.tar.gz"
TARBALL="$HOME/opencode-linux-arm64.tar.gz"

mkdir -p "$ZH_DIR" 2>/dev/null || exit 1

stage() {
    # stage|epoch|total_bytes|file
    printf '%s|%s|%s|%s\n' "$1" "$(date +%s)" "${2:-0}" "${3:-}" >"$ZH_DIR/status" 2>/dev/null
    printf '%s\n' "$(date +%s)" >"$ZH_DIR/beat" 2>/dev/null
}

# Heartbeat so the app can tell "slow" from "wedged".
(
    while kill -0 $$ 2>/dev/null; do
        printf '%s\n' "$(date +%s)" >"$ZH_DIR/beat" 2>/dev/null
        sleep 3
    done
) &

# Keep Termux out of Android's idle path while a turn may be streaming.
if command -v termux-wake-lock >/dev/null 2>&1; then
    timeout 5 termux-wake-lock >/dev/null 2>&1 || true
fi

# --- server password -------------------------------------------------------
# The app hands its per-install device token in OPENCODE_SERVER_PASSWORD. Run by
# hand (no app), generate a stable one so a manual server is still usable.
if [ -z "${OPENCODE_SERVER_PASSWORD:-}" ]; then
    PW_FILE="$ZH_DIR/server.pw"
    if [ ! -s "$PW_FILE" ]; then
        head -c 32 /dev/urandom | base64 | tr -dc 'A-Za-z0-9' | cut -c1-64 >"$PW_FILE"
    fi
    OPENCODE_SERVER_PASSWORD=$(cat "$PW_FILE" 2>/dev/null)
    export OPENCODE_SERVER_PASSWORD
fi

# --- one server bootstrap at a time ---------------------------------------
LK="$ZH_DIR/serve.lock"
take_lock() {
    n=0
    while ! mkdir "$LK" 2>/dev/null; do
        hp=$(cat "$LK/pid" 2>/dev/null)
        if [ -n "$hp" ] && ! kill -0 "$hp" 2>/dev/null; then
            rm -rf "$LK" 2>/dev/null
            continue
        fi
        n=$((n + 1))
        [ "$n" -ge 120 ] && { rm -rf "$LK" 2>/dev/null; break; }
        sleep 1
    done
    echo $$ >"$LK/pid" 2>/dev/null
}
take_lock
trap 'rm -rf "$LK" 2>/dev/null' EXIT INT TERM HUP

# apt must never inherit a dead lane proxy (the lane needs nothing from apt).
no_proxy_run() {
    HTTPS_PROXY= HTTP_PROXY= https_proxy= http_proxy= \
    ALL_PROXY= all_proxy= NO_PROXY='*' no_proxy='*' "$@"
}

# --- lane ------------------------------------------------------------------
if [ -f "$ZH_DIR/up.sh" ]; then
    sh "$ZH_DIR/up.sh" >/dev/null 2>&1 || true
fi
if curl -s --max-time 3 -o /dev/null "http://127.0.0.1:$LANE_PORT/__zh/status" 2>/dev/null; then
    export HTTPS_PROXY="$LANE_PROXY" HTTP_PROXY="$LANE_PROXY"
    export https_proxy="$LANE_PROXY" http_proxy="$LANE_PROXY"
    export NO_PROXY="127.0.0.1,localhost,::1" no_proxy="127.0.0.1,localhost,::1"
    echo "serve: lane attached at $LANE_PROXY" >>"$LOG"
else
    # Fail open: without a proxy the engine still answers on the carrier path.
    echo "serve: lane is down - engine goes direct this run" >>"$LOG"
fi

cd "$HOME" || exit 1

# --- liveness --------------------------------------------------------------
answers() {
    code=$(curl -s -o /dev/null -m 4 -u "opencode:$OPENCODE_SERVER_PASSWORD" \
        -w '%{http_code}' "http://127.0.0.1:$ENGINE_PORT/api/agent" 2>/dev/null)
    case "$code" in
        200|403) return 0 ;;
        401) return 1 ;;   # holds a different password -> stale, replace
        *) return 1 ;;
    esac
}

server_pids() {
    for p in $(ls /proc 2>/dev/null | grep -E '^[0-9]+$'); do
        t=$(tr '\0' ' ' <"/proc/$p/cmdline" 2>/dev/null) || continue
        case "$t" in
            *[o]pencode*serve*) echo "$p" ;;
        esac
    done
}

# A live server is left alone. Exception: one started before the lane existed
# still has no HTTPS_PROXY in its environment and can never pick it up.
if answers; then
    stale=""
    if [ -n "${HTTPS_PROXY:-}" ]; then
        for p in $(server_pids); do
            if ! tr '\0' '\n' <"/proc/$p/environ" 2>/dev/null | grep -qx "HTTPS_PROXY=$HTTPS_PROXY"; then
                stale="$stale $p"
            fi
        done
    fi
    if [ -z "$stale" ]; then
        exit 0
    fi
    echo "server without the current lane env (pid$stale) - restarting once" >>"$LOG"
    for p in $stale; do
        kill -9 "$p" 2>/dev/null || run-as com.termux kill -9 "$p" 2>/dev/null || true
    done
    sleep 2
fi

# Three probes, no answer -> wedged process, replace it.
tries=0
while [ "$tries" -lt 3 ]; do
    answers && exit 0
    tries=$((tries + 1))
    sleep 2
done
if pgrep -f '[o]pencode serve' >/dev/null 2>&1; then
    echo "wedged server detected $(date +%T) - restarting" >>"$LOG"
    for p in $(server_pids); do
        kill -9 "$p" 2>/dev/null || run-as com.termux kill -9 "$p" 2>/dev/null || true
    done
    sleep 1
fi

# --- engine ----------------------------------------------------------------
if [ ! -x "$BIN" ]; then
    mkdir -p "$HOME/.opencode/bin"
    if [ ! -r "$TARBALL" ]; then
        echo "engine missing - downloading $(date +%T)" >>"$LOG"
        stage download "$(stat -c %s "$TARBALL" 2>/dev/null || echo 0)" "$TARBALL"
        curl -L --retry 5 --retry-all-errors -C - --noproxy '*' -o "$TARBALL" "$ENGINE_URL" >>"$LOG" 2>&1
    fi
    stage check 0 "$TARBALL"
    if [ -r "$TARBALL" ] && ! tar -tzf "$TARBALL" >/dev/null 2>&1; then
        echo "engine tarball truncated - refetching $(date +%T)" >>"$LOG"
        rm -f "$TARBALL"
        curl -L --retry 5 --retry-all-errors -C - --noproxy '*' -o "$TARBALL" "$ENGINE_URL" >>"$LOG" 2>&1
    fi
    if [ -r "$TARBALL" ] && tar -tzf "$TARBALL" >/dev/null 2>&1; then
        stage unpack 0
        tar -xzf "$TARBALL" -C "$HOME/.opencode/bin" >>"$LOG" 2>&1
    else
        echo "engine unavailable" >>"$LOG"
        exit 1
    fi
fi

# The engine is a glibc arm64 binary. Run it through glibc-runner (`grun`),
# never proot: proot ptrace-traces every syscall and makes reads unbearably slow.
GRUN="$(command -v grun || true)"
if [ -z "$GRUN" ]; then
    stage glibc 0
    echo "no grun - installing glibc-runner $(date +%T)" >>"$LOG"
    for m in \
        https://packages-cf.termux.dev/apt/termux-main \
        https://mirrors.ustc.edu.cn/termux/apt/termux-main \
        https://mirror.mwt.me/termux/main
    do
        printf 'deb %s stable main\n' "$m" >"$PREFIX/etc/apt/sources.list"
        if no_proxy_run timeout 120 apt-get update -y >>"$LOG" 2>&1 && apt-cache show python >/dev/null 2>&1; then
            break
        fi
    done
    no_proxy_run timeout 240 apt-get install -y glibc-repo >>"$LOG" 2>&1
    timeout 120 dpkg --configure -a >>"$LOG" 2>&1
    no_proxy_run timeout 120 apt-get update -y >>"$LOG" 2>&1
    no_proxy_run timeout 600 apt-get install -y glibc-runner >>"$LOG" 2>&1
    GRUN="$(command -v grun || true)"
fi
if [ -z "$GRUN" ]; then
    echo "no grun (glibc-runner) - refusing to fall back to proot" >>"$LOG"
    exit 2
fi

# --- start + prewarm -------------------------------------------------------
stage start 0
echo "starting serve $(date +%T) via $GRUN" >>"$LOG"
# setsid detaches the engine from the relay shell, so a relay teardown does not
# reap the server. OPENCODE_SERVER_PASSWORD is inherited from this environment.
setsid "$GRUN" "$BIN" serve --port "$ENGINE_PORT" --hostname 127.0.0.1 >>"$LOG" 2>&1 </dev/null &

i=0
while [ "$i" -lt 60 ]; do
    answers && break
    i=$((i + 1))
    sleep 2
done
for r in agent session provider model; do
    t0=$(date +%s)
    curl -s -o /dev/null -m 300 -u "opencode:$OPENCODE_SERVER_PASSWORD" \
        "http://127.0.0.1:$ENGINE_PORT/api/$r" >/dev/null 2>&1
    echo "prewarm $r $(( $(date +%s) - t0 ))s" >>"$LOG"
done
stage ready 0
echo "serve ready $(date +%T)" >>"$LOG"
