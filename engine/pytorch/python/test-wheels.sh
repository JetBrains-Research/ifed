#!/usr/bin/env bash
set -euo pipefail
shopt -s nullglob

SCRIPT_DIR=$(cd "$(dirname "$0")" && pwd)
DIST_DIR=$(cd "${1:-$SCRIPT_DIR/dist}" && pwd)
case "$(uname -s)/$(uname -m)" in
  Darwin/arm64) native_tag='macosx_*_arm64' ;;
  Linux/x86_64) native_tag='linux_x86_64' ;;
  Linux/aarch64) native_tag='linux_aarch64' ;;
  *) echo "Unsupported wheel test platform: $(uname -sm)" >&2; exit 1 ;;
esac

one_wheel() {
  if [ "$#" -ne 1 ]; then
    echo "Expected one matching wheel, found $#. Build into a clean dist directory first." >&2
    exit 1
  fi
  printf '%s\n' "$1"
}

sdk_wheel=$(one_wheel "$DIST_DIR"/ifed_sdk-*-py3-none-any.whl)
server_wheel=$(one_wheel "$DIST_DIR"/ifed_server_abi-*-py3-none-any.whl)
agent_wheel=$(one_wheel "$DIST_DIR"/ifed_agent_abi-*-py3-none-$native_tag.whl)
test_dir=$(mktemp -d)
trap 'rm -rf "$test_dir"' EXIT
cp "$SCRIPT_DIR/wheel-smoke.py" "$test_dir/"
cd "$test_dir"

unset IFED_BRIDGE_PATH PYTHONPATH PYTHONHOME LD_LIBRARY_PATH DYLD_LIBRARY_PATH DYLD_FALLBACK_LIBRARY_PATH
uv --no-config venv --python "${UV_PYTHON:-3.13}" venv
uv --no-config pip install --python venv/bin/python \
  --index https://download.pytorch.org/whl/cpu --default-index https://pypi.org/simple \
  --index-strategy unsafe-first-match "$sdk_wheel" "$server_wheel" "$agent_wheel"
uv --no-config pip check --python venv/bin/python
venv/bin/python -I wheel-smoke.py
