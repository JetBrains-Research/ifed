#!/usr/bin/env bash
# Run the default test suite: everything NOT tagged @Tag("big") or @Tag("performance").
# See docs/dev/testing.md for the catalog.
#
# Usage:
#   ./test-small.sh                              # full default suite
#   ./test-small.sh --rerun-tasks                # full default suite, force rerun
#   ./test-small.sh :tool:test                   # one module
#   ./test-small.sh :tool:test --tests "FooTest" # one test
set -euo pipefail
cd "$(dirname "$0")"

# Default to the `test` aggregator unless the user supplied an explicit task
# (anything starting with `:`, or the literal `test`).
has_task=false
for arg in "$@"; do
  case "$arg" in
    :*|test) has_task=true; break;;
  esac
done

if $has_task; then
  exec ./gradlew "$@"
else
  exec ./gradlew test "$@"
fi
