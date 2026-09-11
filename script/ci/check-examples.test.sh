#!/usr/bin/env bash
#
# Unit tests for check-examples.sh: the verdict it reaches on a suite log, and that the
# format it parses is still the one examples/test.sh prints.
#
# Usage:
#   check-examples.test.sh
#
set -euo pipefail

SCRIPT_DIR=$(cd "$(dirname "$0")" && pwd)
REPO_ROOT=$(cd "$SCRIPT_DIR/../.." && pwd)
GATE="$SCRIPT_DIR/check-examples.sh"

TMP_DIR=$(mktemp -d)
trap 'rm -rf "$TMP_DIR"' EXIT
LOG="$TMP_DIR/suite.log"

die() { echo "check-examples.test.sh: $*" >&2; exit 1; }

fail_case() {
  echo "FAIL  $1"
  echo "  expected: $2"
  echo "  actual:   $3"
  exit 1
}

# name, log content, substring stdout must contain
check_ok() {
  local name=$1 content=$2 expected=$3
  local actual status=0
  printf '%s' "$content" > "$LOG"
  actual=$("$GATE" "$LOG" stgn 2>&1) || status=$?
  if [[ $status -eq 0 && "$actual" == *"$expected"* ]]; then
    echo "PASS  $name"
  else
    fail_case "$name" "exit 0 mentioning '$expected'" "'$actual' at exit $status"
  fi
}

# name, log content, substring the failure must mention
check_fails() {
  local name=$1 content=$2 expected=$3
  local actual status=0
  printf '%s' "$content" > "$LOG"
  actual=$("$GATE" "$LOG" stgn 2>&1) || status=$?
  if [[ $status -ne 0 && "$actual" == *"$expected"* ]]; then
    echo "PASS  $name"
  else
    fail_case "$name" "non-zero exit mentioning '$expected' (exit was $status)" "$actual"
  fi
}

SUMMARY='Total: 4 passed, 0 failed, 0 timeout, 0 error, 0 skipped (out of 4)'

check_ok "a suite that passed everything is accepted" \
  "$SUMMARY"$'\n' 'stgn: 4 of 4 examples passed, 0 skipped'

check_ok "the one example that never runs remotely may skip" \
  $'Total: 3 passed, 0 failed, 0 timeout, 0 error, 1 skipped (out of 4)\n' \
  'stgn: 3 of 4 examples passed, 1 skipped'

check_ok "the suite's own colour codes do not hide the summary" \
  $'\033[1mTotal: 4 passed, 0 failed, 0 timeout, 0 error, 0 skipped (out of 4)\033[0m\n' \
  'stgn: 4 of 4 examples passed, 0 skipped'

check_fails "an all-skipped run verified nothing" \
  $'Total: 0 passed, 0 failed, 0 timeout, 0 error, 4 skipped (out of 4)\n' \
  'verified nothing against stgn: 0 of 4 examples passed'

check_fails "setup failures hiding as skips are caught" \
  $'Total: 1 passed, 0 failed, 0 timeout, 0 error, 3 skipped (out of 4)\n' \
  'skipped 3 of 4 examples against stgn'

check_fails "a suite that died before reporting fails" \
  $'  Submitting tasks...\n    PASS  pytorch-iris\n' \
  'printed no summary against stgn'

check_fails "an example printing the summary line itself is not trusted" \
  "$SUMMARY"$'\n'"$SUMMARY"$'\n' \
  'more than one summary line'

check_fails "an indented summary is not the suite's" \
  "  $SUMMARY"$'\n' \
  'printed no summary against stgn'

check_fails "a summary carrying trailing text is not the suite's" \
  "$SUMMARY"$' and all is well\n' \
  'printed no summary against stgn'

rm -f "$LOG"
out=$("$GATE" "$TMP_DIR/absent.log" stgn 2>&1) && die "a missing log passed the gate"
[[ "$out" == *"the suite left no log at"* ]] || die "wrong message for a missing log: $out"
echo "PASS  a missing log fails instead of passing"

out=$("$GATE" 2>&1) && die "no arguments passed the gate"
[[ "$out" == *"usage: "* ]] || die "wrong message for missing arguments: $out"
echo "PASS  missing arguments fail with the usage line"

# The gate parses another script's output, so render that script's real format and feed it in.
BOLD=$'\033[1m' NC=$'\033[0m'
fmt=$(sed -n 's/^printf "\(\${BOLD}Total: .*\)" \\$/\1/p' "$REPO_ROOT/examples/test.sh")
[[ -n "$fmt" ]] || die "cannot find the summary printf in examples/test.sh - the gate parses it"
eval "fmt=\"$fmt\""  # the colour vars are text until a second pass expands them
check_ok "the summary examples/test.sh prints today still parses" \
  "$(printf "$fmt" 3 0 0 0 1 4)"$'\n' \
  'stgn: 3 of 4 examples passed, 1 skipped'

echo "all check-examples.sh tests passed"
