#!/usr/bin/env bash
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/../.." && pwd)
TMP_DIR=$(mktemp -d)
trap 'rm -rf "$TMP_DIR"' EXIT
mkdir -p "$TMP_DIR/script/ci" "$TMP_DIR/agent/factory/build/libs" "$TMP_DIR/bin" "$TMP_DIR/dist"
cp "$ROOT/script/ci/publish-agent-sdk.sh" "$TMP_DIR/script/ci/"
printf '2.3.13\n' > "$TMP_DIR/agent/VERSION"
export PUBLISH_TEST_LOG="$TMP_DIR/commands.log"

cat > "$TMP_DIR/gradlew" <<'SH'
#!/usr/bin/env bash
printf '%s\n' "$@" > "$PUBLISH_TEST_LOG"
exit "${PUBLISH_TEST_EXIT:-0}"
SH
chmod +x "$TMP_DIR/gradlew"

missing_artifacts_fail() {
  if "$TMP_DIR/script/ci/publish-agent-sdk.sh" > "$TMP_DIR/out" 2>&1; then
    echo "FAIL missing artifacts must not publish"
    exit 1
  fi
  grep -q 'Missing built agent SDK artifact' "$TMP_DIR/out"
  test ! -f "$PUBLISH_TEST_LOG"
}

missing_artifacts_fail
echo "PASS no SDK artifacts fails without invoking Gradle"

printf 'stale\n' > "$TMP_DIR/agent/factory/build/libs/agent-factory-2.3.12-all.jar"
missing_artifacts_fail
echo "PASS stale SDK version fails without invoking Gradle"

printf 'built\n' > "$TMP_DIR/agent/factory/build/libs/agent-factory-2.3.13-all.jar"
missing_artifacts_fail
echo "PASS missing sources fails without invoking Gradle"

printf 'sources\n' > "$TMP_DIR/agent/factory/build/libs/agent-factory-2.3.13-sources.jar"
"$TMP_DIR/script/ci/publish-agent-sdk.sh" --dry-run
grep -qx ':agent:factory:publish' "$PUBLISH_TEST_LOG"
grep -qx ':agent:factory:shadowJar' "$PUBLISH_TEST_LOG"
grep -qx ':agent:factory:sourcesJar' "$PUBLISH_TEST_LOG"
test "$(grep -cx -- '-x' "$PUBLISH_TEST_LOG")" = 2
grep -qx -- '--dry-run' "$PUBLISH_TEST_LOG"
! grep -qx 'clean' "$PUBLISH_TEST_LOG"
echo "PASS publishing excludes the JAR producers and does not clean"

status=0
PUBLISH_TEST_EXIT=9 "$TMP_DIR/script/ci/publish-agent-sdk.sh" || status=$?
test "$status" = 9
echo "PASS Maven publication failures propagate"

cat > "$TMP_DIR/bin/uv" <<'SH'
#!/usr/bin/env bash
printf '%s\n' "$@" > "$PUBLISH_TEST_LOG"
SH
chmod +x "$TMP_DIR/bin/uv"
printf '6.0.0\n' > "$TMP_DIR/VERSION"
touch "$TMP_DIR/dist/ifed_sdk-6.0.0-py3-none-any.whl"
PATH="$TMP_DIR/bin:$PATH" UV_PUBLISH_USERNAME=test UV_PUBLISH_PASSWORD=test \
  make -s -C "$TMP_DIR" -f "$ROOT/engine/pytorch/python/Makefile" publish-dist
test "$(head -n 3 "$PUBLISH_TEST_LOG")" = $'tool\nrun\n--from'
grep -qx 'twine>=5.0,<6' "$PUBLISH_TEST_LOG"
grep -qx 'upload' "$PUBLISH_TEST_LOG"
grep -qx 'dist/ifed_sdk-6.0.0-py3-none-any.whl' "$PUBLISH_TEST_LOG"
echo "PASS wheel upload uses standalone Twine and existing artifacts"

python3 "$ROOT/script/ci/test_publish_credentials.py"

echo "all artifact publication tests passed"
