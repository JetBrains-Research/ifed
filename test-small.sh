#!/usr/bin/env bash
# Run the default test suite: everything NOT tagged @Tag("big") or @Tag("performance").
# See docs/dev/testing.md for the catalog.
#
# Usage:
#   ./test-small.sh                              # full default suite
#   ./test-small.sh --rerun-tasks                # force rerun
#   ./test-small.sh :tool:test                   # one module
#   ./test-small.sh :tool:test --tests "FooTest" # one test
set -uo pipefail
cd "$(dirname "$0")"
START_TIME=$SECONDS

has_task=false
for arg in "$@"; do
  case "$arg" in
    :*|test) has_task=true; break;;
  esac
done

TMP=$(mktemp)
trap 'rm -f "$TMP"' EXIT

# sed strips noise. tee runs BEFORE sed so $TMP has raw output (including ##STATS
# markers the awk needs); sed removes them from the displayed output.
filter='/^[0-9]+ tests completed/d
/^##STATS /d
/^FAILURE: Build/d
/^[0-9]+: Task failed/d
/^-{3,}$/d
/^={3,}$/d
/^\* What went wrong:/d
/^Execution failed for task/d
/^> There were failing tests/d
/^\* Try:/d
/^> Run with/d
/^> Cannot access/d
/^> Could not write/d
/^> java\./d
/^   > /d
/^> A build operation/d
/^      Could not write/d
/^BUILD (SUCCESSFUL|FAILED) in/d
/^Configuration cache entry/d
/^Deprecated Gradle features/d
/^You can use/d
/^For more on this/d
/^-- /d
/^\[[[:space:]0-9]+%\] /d
/replacing existing signature/d
/install_name_tool: warning/d
/invalidate the code signature/d
/^Warning: dataset/d
/net\.openhft\.chronicle/d
/^SLF4J/d
/^> Task /d
/^<[-=]* > [0-9]+ /d
/^WARNING: All log messages before absl/d
/^I0000 /d
/^init\(\) =>/d
/^prepare\(\) =>/d
/^federate\(\) =>/d
/^aggregate\(\) =>/d
/^finalize\(\) =>/d
/^agent [0-9]+:/d
/^$/d'

# Colorize PASS/FAIL/SKIP when stdout is a terminal.
if [ -t 1 ]; then
  E=$'\033'
  green="${E}[32m"; red="${E}[31m"; yellow="${E}[33m"; reset="${E}[0m"
  colorize="s/^(  )PASS /\1${green}PASS${reset} /;s/^(  )FAIL /\1${red}FAIL${reset} /;s/^(  )SKIP /\1${yellow}SKIP${reset} /;s/^(    FAIL )/${red}\1${reset}/"
else
  green=''; red=''; yellow=''; reset=''
  colorize=''
fi

if $has_task; then
  ./gradlew --quiet --console=plain "$@" 2>&1 | tee "$TMP" | sed -l -E "$filter" | sed -l -E "$colorize"
else
  ./gradlew --quiet --console=plain test "$@" 2>&1 | tee "$TMP" | sed -l -E "$filter" | sed -l -E "$colorize"
fi
exit_code=${PIPESTATUS[0]}

if [ -t 1 ]; then
  green=$'\033[32m'; red=$'\033[31m'; yellow=$'\033[33m'; reset=$'\033[0m'
else
  green=''; red=''; yellow=''; reset=''
fi

awk -v green="$green" -v red="$red" -v yellow="$yellow" -v reset="$reset" '
/^##STATS / {
  for (i = 1; i <= NF; i++) {
    if ($i ~ /^total=/) { gsub(/total=/, "", $i); total += $i }
    if ($i ~ /^pass=/)  { gsub(/pass=/,  "", $i); pass  += $i }
    if ($i ~ /^fail=/)  { gsub(/fail=/,  "", $i); fail  += $i }
    if ($i ~ /^skip=/)  { gsub(/skip=/,  "", $i); skip  += $i }
  }
}
END {
  pc = (pass > 0) ? green : ""; pr = (pass > 0) ? reset : ""
  fc = (fail > 0) ? red : "";   fr = (fail > 0) ? reset : ""
  sc = (skip > 0) ? yellow : ""; sr = (skip > 0) ? reset : ""
  printf "\nOVERALL  total=%d  %spass=%d%s  %sfail=%d%s  %sskip=%d%s\n", total, pc, pass, pr, fc, fail, fr, sc, skip, sr
}' "$TMP"

elapsed=$(( SECONDS - START_TIME ))
if [ "$exit_code" -eq 0 ]; then
  echo "${green}BUILD OK${reset} in ${elapsed}s"
else
  echo "${red}BUILD FAILED${reset} in ${elapsed}s (exit $exit_code)"
fi
exit "$exit_code"
