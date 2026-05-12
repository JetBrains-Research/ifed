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

# ##STATS written by TestOutputState to build/.test-stats.
# Truncate before run so counters reset in the daemon singleton.
STATS=build/.test-stats
mkdir -p build
echo "GEN:$$" > "$STATS"

# Colorizer: progress lines ([N] pass:...) get cursor-up + color.
# Failure lines (##FAIL) get red. Everything else passes through.
colorize='
use strict; $|=1;
my $prev=0;
while(<STDIN>){
  chomp;
  if(/^\[(\d+)\] /){
    print "\033[A\r\033[K" if $prev;
    $prev=1;
    s/\bpass:(\d+)/\033[32mpass:$1\033[0m/;
    s/\bfail:(\d+)/\033[31mfail:$1\033[0m/;
    s/\bskip:(\d+)/\033[33mskip:$1\033[0m/;
    s/\| (.*)$/\033[2m| $1\033[0m/;
    print "$_\n";
  } elsif(/^##FAIL /){
    print "\033[A\r\033[K" if $prev; $prev=0;
    s/^##FAIL /  \033[31mFAIL\033[0m  \033[1m/;
    print "$_\033[0m\n";
  } else {
    $prev=0 if /^$/;
    print "$_\n";
  }
}
'

if $has_task; then
  ./gradlew --quiet --console=plain "$@" 2>/dev/null | perl -e "$colorize"
else
  ./gradlew --quiet --console=plain test "$@" 2>/dev/null | perl -e "$colorize"
fi
exit_code=${PIPESTATUS[0]}

if [ -t 1 ]; then
  E=$'\033'
  green="${E}[32m"; red="${E}[31m"; yellow="${E}[33m"; reset="${E}[0m"
else
  green=''; red=''; yellow=''; reset=''
fi

printf "\r\033[K"

awk -v green="$green" -v red="$red" -v yellow="$yellow" -v reset="$reset" '
/##STATS / {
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
  printf "OVERALL  total=%d  %spass=%d%s  %sfail=%d%s  %sskip=%d%s\n", total, pc, pass, pr, fc, fail, fr, sc, skip, sr
}' "$STATS"

elapsed=$(( SECONDS - START_TIME ))
if [ "$exit_code" -eq 0 ]; then
  echo "${green}BUILD OK${reset} in ${elapsed}s"
else
  echo "${red}BUILD FAILED${reset} in ${elapsed}s (exit $exit_code)"
fi
exit "$exit_code"
