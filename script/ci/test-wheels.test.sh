#!/usr/bin/env bash
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/../.." && pwd)
TMP_DIR=$(mktemp -d)
trap 'rm -rf "$TMP_DIR"' EXIT
mkdir -p "$TMP_DIR/bin" "$TMP_DIR/dist"
export WHEEL_TEST_LOG="$TMP_DIR/uv.log"
export PATH="$TMP_DIR/bin:$PATH"
export WHEEL_TEST_OS=Linux WHEEL_TEST_ARCH=x86_64

cat > "$TMP_DIR/bin/uname" <<'SH'
#!/usr/bin/env bash
case "$1" in
  -s) echo "$WHEEL_TEST_OS" ;;
  -m) echo "$WHEEL_TEST_ARCH" ;;
  -sm) echo "$WHEEL_TEST_OS $WHEEL_TEST_ARCH" ;;
esac
SH

cat > "$TMP_DIR/bin/uv" <<'SH'
#!/usr/bin/env bash
set -eu
[ -z "${IFED_BRIDGE_PATH:-}${PYTHONPATH:-}${UV_FIND_LINKS:-}" ]
printf '%s\n' "$@" >> "$WHEEL_TEST_LOG"
case "$2" in
  venv)
    mkdir -p venv/bin
    cat > venv/bin/python <<'PY'
#!/usr/bin/env bash
set -eu
[ "$1" = -I ] && [ "$2" = wheel-smoke.py ] && [ -f "$2" ]
echo smoke >> "$WHEEL_TEST_LOG"
PY
    chmod +x venv/bin/python
    ;;
  pip)
    if [ "$3" = install ] && [ "${WHEEL_TEST_FAIL_INSTALL:-0}" = 1 ]; then exit 9; fi
    ;;
esac
SH
chmod +x "$TMP_DIR/bin/uname" "$TMP_DIR/bin/uv"

touch "$TMP_DIR/dist/ifed-6.0.0-py3-none-any.whl"
touch "$TMP_DIR/dist/ifed_server_abi-2.0.1-py3-none-any.whl"

run_case() {
  local name=$1 expected=$2 status=0
  : > "$WHEEL_TEST_LOG"
  IFED_BRIDGE_PATH=/unwanted PYTHONPATH=/unwanted UV_FIND_LINKS=/unwanted \
    bash "$ROOT/engine/pytorch/python/test-wheels.sh" "$TMP_DIR/dist" > "$TMP_DIR/out" 2>&1 || status=$?
  if [ "$status" != "$expected" ]; then
    echo "FAIL $name: expected exit $expected, got $status"
    cat "$TMP_DIR/out"
    exit 1
  fi
  echo "PASS $name"
}

run_case "missing native wheel fails by default" 1
test ! -s "$WHEEL_TEST_LOG"

export IFED_TEST_PUBLISHED_AGENT=1
run_case "pure wheels use the published ABI" 0
! grep -q 'packages.jetbrains.team' "$WHEEL_TEST_LOG"
grep -q '^--only-binary$' "$WHEEL_TEST_LOG"
grep -q '^ifed-agent-abi$' "$WHEEL_TEST_LOG"
grep -q 'ifed-6.0.0-py3-none-any.whl' "$WHEEL_TEST_LOG"
grep -q '^smoke$' "$WHEEL_TEST_LOG"
! grep -q 'ifed_agent_abi-' "$WHEEL_TEST_LOG"

export WHEEL_TEST_FAIL_INSTALL=1
run_case "published ABI install failure fails the job" 9
! grep -q '^smoke$' "$WHEEL_TEST_LOG"
unset WHEEL_TEST_FAIL_INSTALL

export IFED_TEST_PUBLISHED_AGENT=0
touch "$TMP_DIR/dist/ifed_agent_abi-3.0.1-py3-none-manylinux_2_39_x86_64.whl"
touch "$TMP_DIR/dist/ifed_agent_abi-3.0.1-py3-none-manylinux_2_39_aarch64.whl"
touch "$TMP_DIR/dist/ifed_agent_abi-3.0.1-py3-none-macosx_11_0_arm64.whl"
run_case "Linux selects its local native wheel" 0
grep -q 'ifed_agent_abi-3.0.1-py3-none-manylinux_2_39_x86_64.whl' "$WHEEL_TEST_LOG"
! grep -q 'manylinux_2_39_aarch64.whl\|macosx_11_0_arm64.whl\|packages.jetbrains.team' "$WHEEL_TEST_LOG"

export WHEEL_TEST_OS=Darwin WHEEL_TEST_ARCH=arm64
run_case "macOS selects its local native wheel" 0
grep -q 'ifed_agent_abi-3.0.1-py3-none-macosx_11_0_arm64.whl' "$WHEEL_TEST_LOG"

touch "$TMP_DIR/dist/ifed_agent_abi-3.0.2-py3-none-macosx_11_0_arm64.whl"
run_case "ambiguous native wheels fail" 1

export IFED_TEST_PUBLISHED_AGENT=1
run_case "published mode does not use leftover native wheels" 0
! grep -q 'ifed_agent_abi-' "$WHEEL_TEST_LOG"

export IFED_TEST_PUBLISHED_AGENT=invalid
run_case "invalid published mode fails" 1

echo "all wheel installer tests passed"
