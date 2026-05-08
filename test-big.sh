#!/usr/bin/env bash
# Run the default suite plus @Tag("big") tests
# (CLI end-to-end, dockerized isolation). See docs/dev/testing.md.
#
# Usage:
#   ./test-big.sh                              # default suite + big
#   ./test-big.sh --rerun-tasks                # default suite + big, force rerun
#   ./test-big.sh :tool:test                   # one module + big
#   ./test-big.sh :tool:test --tests "FooTest" # one test + big
set -euo pipefail
cd "$(dirname "$0")"

# PyTorch big tests need libtorch native libs in place; harmless no-op if already built.
./gradlew :engine:pytorch:agent:copyLibtorchDeps

has_task=false
for arg in "$@"; do
  case "$arg" in
    :*|test) has_task=true; break;;
  esac
done

if $has_task; then
  exec ./gradlew "$@" -Pbig
else
  exec ./gradlew test "$@" -Pbig
fi
