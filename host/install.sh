#!/data/data/com.termux/files/usr/bin/sh
# ZH Code - install the Termux host pieces into $HOME/.zh.
# Run from a checkout:  sh host/install.sh
set -eu

HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/.." && pwd)
ZH_DIR="$HOME/.zh"

mkdir -p "$ZH_DIR"
cp "$HERE/serve.sh" "$ZH_DIR/serve.sh"
cp "$HERE/up.sh" "$ZH_DIR/up.sh"
chmod 700 "$ZH_DIR/serve.sh" "$ZH_DIR/up.sh"

# Lane binary: reuse an already built one, or build it if a compiler exists.
if [ -f "$ROOT/lane/zh_lane" ]; then
    cp "$ROOT/lane/zh_lane" "$HOME/zh_lane"
elif command -v make >/dev/null 2>&1 && command -v clang++ >/dev/null 2>&1; then
    make -C "$ROOT/lane"
    cp "$ROOT/lane/zh_lane" "$HOME/zh_lane"
elif [ -n "${ZH_LANE_URL:-}" ]; then
    echo "lane binary will be downloaded by up.sh from $ZH_LANE_URL"
else
    echo "note: no lane binary yet - build with 'make -C lane' (needs clang++) and copy to \$HOME/zh_lane" >&2
fi
[ -f "$HOME/zh_lane" ] && chmod 700 "$HOME/zh_lane"

echo "installed to $ZH_DIR"
echo "next: OPENCODE_SERVER_PASSWORD=<token from the app> sh $ZH_DIR/serve.sh"
