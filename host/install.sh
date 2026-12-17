#!/data/data/com.termux/files/usr/bin/sh
set -eu
umask 077
HERE=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
ROOT=$(dirname "$HERE")
ZH_HOME=${ZH_HOME:-$HOME}
ZH_DIR="$ZH_HOME/.zh"
mkdir -p "$ZH_DIR/bin"
if ! command -v clang++ >/dev/null || ! command -v make >/dev/null || ! command -v flock >/dev/null; then
    command -v pkg >/dev/null || { printf '%s\n' 'Install clang, make, curl and util-linux first.' >&2; exit 1; }
    env -u HTTPS_PROXY -u HTTP_PROXY -u https_proxy -u http_proxy -u ALL_PROXY -u all_proxy \
        pkg install -y clang make curl util-linux python
fi
make -C "$ROOT/lane"
cp "$ROOT/lane/zh_lane" "$ZH_DIR/bin/zh_lane.new"
chmod 700 "$ZH_DIR/bin/zh_lane.new"
mv "$ZH_DIR/bin/zh_lane.new" "$ZH_DIR/bin/zh_lane"
for script in serve.sh up.sh control.sh verify.sh route_proof.py; do
    cp "$HERE/$script" "$ZH_DIR/$script.new"
    chmod 700 "$ZH_DIR/$script.new"
    mv "$ZH_DIR/$script.new" "$ZH_DIR/$script"
done
printf '%s\n' "ZH host installed in $ZH_DIR"
