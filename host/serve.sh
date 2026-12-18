#!/data/data/com.termux/files/usr/bin/sh
# ZH owns its engine, port, PID and data. Never scan for or kill other servers.
set -eu
umask 077
ZH_HOME=${ZH_HOME:-$HOME}
ZH_DIR="$ZH_HOME/.zh"
ENGINE_PORT=${ZH_ENGINE_PORT:-4097}
LANE_PORT=${ZH_LANE_PORT:-41989}
BIN=${ZH_ENGINE_BIN:-$ZH_DIR/engine/opencode}
ENGINE_VERSION=v2.4.1
ENGINE_SHA256=cb28cf94541aeb62a4b2ea5997a99b5dd6bae595a772f36fbe279299f2032a4f
ENGINE_URL="https://github.com/anomalyco/opencode/releases/download/$ENGINE_VERSION/opencode-linux-arm64.tar.gz"
mkdir -p "$ZH_DIR" "$ZH_DIR/tmp"
export TMPDIR="${TMPDIR:-$ZH_DIR/tmp}"
export TMP="$TMPDIR" TEMP="$TMPDIR"
LOG="$ZH_DIR/serve.log"

stage() {
    printf '%s|%s|%s|%s\n' "$1" "$(date +%s)" "${2:-0}" "${3:-}" >"$ZH_DIR/status.new"
    mv "$ZH_DIR/status.new" "$ZH_DIR/status"
}
fail() { stage "$1"; printf '%s\n' "$2" >>"$LOG"; exit 1; }
no_proxy_run() {
    env -u HTTPS_PROXY -u HTTP_PROXY -u https_proxy -u http_proxy -u ALL_PROXY -u all_proxy \
        NO_PROXY='*' no_proxy='*' "$@"
}
command -v curl >/dev/null || fail dependencies 'Install curl in Termux first.'
command -v flock >/dev/null || fail dependencies 'Install util-linux in Termux first.'
command -v python3 >/dev/null || fail dependencies 'Install python in Termux first.'
# Kernel releases flock even after a crash. A second launcher never steals it.
exec 9>"$ZH_DIR/serve.lock"
flock -n 9 || exit 0

if [ -z "${OPENCODE_SERVER_PASSWORD:-}" ]; then
    if [ ! -s "$ZH_DIR/server.pw" ]; then
        od -An -N32 -tx1 /dev/urandom | tr -d ' \n' >"$ZH_DIR/server.pw"
    fi
    OPENCODE_SERVER_PASSWORD=$(cat "$ZH_DIR/server.pw")
fi
case "$OPENCODE_SERVER_PASSWORD" in
    *[!a-fA-F0-9]*|'') fail password 'The device token must be 64 hexadecimal characters.' ;;
esac
[ "${#OPENCODE_SERVER_PASSWORD}" -eq 64 ] || fail password 'Invalid device token length.'
export OPENCODE_SERVER_PASSWORD
printf '%s' "$OPENCODE_SERVER_PASSWORD" >"$ZH_DIR/server.pw.new"
mv "$ZH_DIR/server.pw.new" "$ZH_DIR/server.pw"

answers() {
    response=$(no_proxy_run curl -sS --max-time 3 --user "opencode:$OPENCODE_SERVER_PASSWORD" \
        -o "$ZH_DIR/probe.json" -w '%{http_code}' "http://127.0.0.1:$ENGINE_PORT/api/info" 2>/dev/null || true)
    if [ "$response" = 200 ]; then
        if python3 -c 'import json,sys; value=json.load(open(sys.argv[1])); sys.exit(0 if isinstance(value,dict) and value.get("version")==sys.argv[2] else 1)' \
            "$ZH_DIR/probe.json" "${ENGINE_VERSION#v}" 2>/dev/null; then
            printf '200'
        else
            printf 'incompatible'
        fi
    else
        printf '%s' "$response"
    fi
}
code=$(answers)
case "$code" in
    401|403) fail auth_conflict 'A server on the ZH port rejected this device token. No process was killed.' ;;
    incompatible) fail incompatible 'The ZH port returned an unexpected server version or document.' ;;
esac

stage lane
sh "$ZH_DIR/up.sh" >>"$LOG" 2>&1 || fail lane_failed 'The lane could not start; refusing a silent direct fallback.'
[ "$code" != 200 ] || { stage ready; exit 0; }

if [ ! -x "$BIN" ]; then
    case "$(uname -m)" in aarch64|arm64) ;; *) fail architecture 'The pinned engine requires arm64.' ;; esac
    mkdir -p "$ZH_DIR/downloads" "$ZH_DIR/engine"
    archive="$ZH_DIR/downloads/opencode-$ENGINE_VERSION.tar.gz"
    stage download 128876799 "$archive.part"
    no_proxy_run curl --fail --location --retry 3 --connect-timeout 15 --max-time 900 \
        -o "$archive.part" "$ENGINE_URL" >>"$LOG" 2>&1 || fail download_failed 'Engine download failed; the installed engine is unchanged.'
    stage verify
    actual=$(sha256sum "$archive.part")
    [ "${actual%% *}" = "$ENGINE_SHA256" ] || fail checksum_failed 'Engine SHA-256 mismatch; installation stopped.'
    mv "$archive.part" "$archive"
    stage unpack
    # Extract only the selected regular member, never arbitrary archive paths.
    tar -xOzf "$archive" opencode >"$BIN.new" || fail unpack_failed 'No opencode member in the verified archive.'
    chmod 700 "$BIN.new"
    mv "$BIN.new" "$BIN"
fi

GRUN=${ZH_GRUN:-$(command -v grun || true)}
if [ -z "$GRUN" ]; then
    stage glibc
    command -v pkg >/dev/null || fail dependencies 'Install glibc-runner in Termux.'
    no_proxy_run pkg install -y glibc-repo >>"$LOG" 2>&1 || fail glibc_failed 'glibc-repo installation failed.'
    no_proxy_run pkg install -y glibc-runner >>"$LOG" 2>&1 || fail glibc_failed 'glibc-runner installation failed.'
    GRUN=$(command -v grun || true)
fi
[ -n "$GRUN" ] || fail glibc_failed 'glibc-runner is missing.'

mkdir -p "$ZH_DIR/config" "$ZH_DIR/data" "$ZH_DIR/state" "$ZH_DIR/cache"
stage start
cd "${ZH_PROJECT_DIR:-$ZH_HOME}"
# Close the launcher lock in children. Keeping fd 9 open would lock all future starts.
env HTTPS_PROXY="http://127.0.0.1:$LANE_PORT" HTTP_PROXY="http://127.0.0.1:$LANE_PORT" \
    https_proxy="http://127.0.0.1:$LANE_PORT" http_proxy="http://127.0.0.1:$LANE_PORT" \
    NO_PROXY='127.0.0.1,localhost,::1' no_proxy='127.0.0.1,localhost,::1' \
    XDG_CONFIG_HOME="$ZH_DIR/config" XDG_DATA_HOME="$ZH_DIR/data" \
    XDG_STATE_HOME="$ZH_DIR/state" XDG_CACHE_HOME="$ZH_DIR/cache" \
    setsid "$GRUN" "$BIN" serve --port "$ENGINE_PORT" --hostname 127.0.0.1 \
    >>"$LOG" 2>&1 </dev/null 9>&- &
engine_pid=$!
printf '%s\n' "$engine_pid" >"$ZH_DIR/engine.pid"
i=0
while [ "$i" -lt 60 ]; do
    code=$(answers)
    case "$code" in
        200) stage ready; exit 0 ;;
        401|403) fail auth_conflict 'Engine authentication failed; no other process was replaced.' ;;
        incompatible) fail incompatible 'The engine returned an unexpected server version or document.' ;;
    esac
    kill -0 "$engine_pid" 2>/dev/null || fail engine_exited 'Engine exited. See the private host log.'
    i=$((i + 1))
    sleep 1
done
fail startup_timeout 'The engine did not pass its authenticated health check in 60 seconds.'
