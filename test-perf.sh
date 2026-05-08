#!/usr/bin/env bash
# Run the default suite plus @Tag("performance") micro-benchmarks.
# These tests print timing numbers rather than assert correctness; run them
# when you want to measure, not as part of routine regression coverage.
# See docs/dev/testing.md.
#
# Usage:
#   ./test-perf.sh                                                      # default + perf
#   ./test-perf.sh test --tests "*PerformanceTest"                      # perf-only across modules
#   ./test-perf.sh :driver:server:test --tests "PerformanceTest"        # one perf suite
set -euo pipefail
cd "$(dirname "$0")"

# PyTorch perf tests need libtorch native libs in place; harmless no-op if already built.
./gradlew :engine:pytorch:agent:copyLibtorchDeps

has_task=false
for arg in "$@"; do
  case "$arg" in
    :*|test) has_task=true; break;;
  esac
done

if $has_task; then
  exec ./gradlew "$@" -Pperformance
else
  exec ./gradlew test "$@" -Pperformance
fi
