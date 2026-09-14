#!/usr/bin/env bash
#
# Blocking CD gate: the example suite must have verified the deployment it ran against.
#
# Usage:
#   check-examples.sh <log-file> <env>
#
# examples/test.sh reports an all-skipped run as green, so this reads its summary line instead.
#
set -euo pipefail

# The smoke set stgn and prod run holds nothing should_skip() drops, so a skip means a broken setup.
MAX_SKIPS=0

die() { echo "$0: $*" >&2; exit 1; }

log="${1:-}"
env_name="${2:-}"
[[ -n "$log" && -n "$env_name" ]] || die "usage: $0 <log-file> <env>"
[[ -f "$log" ]] || die "the suite left no log at $log"

esc=$'\033'
summaries=$(sed -E "s/${esc}\[[0-9;]*m//g" "$log" | sed -E -n \
  's/^Total: ([0-9]+) passed, ([0-9]+) failed, ([0-9]+) timeout, ([0-9]+) error, ([0-9]+) skipped \(out of ([0-9]+)\)$/\1 \5 \6/p')

[[ -n "$summaries" ]] ||
  die "the example suite printed no summary against $env_name: it died before reporting."
[[ "$(wc -l <<< "$summaries")" -eq 1 ]] ||
  die "the log holds more than one summary line, so none of them can be trusted:
$(sed 's/^/  /' <<< "$summaries")"

read -r passed skipped total <<< "$summaries"

(( passed > 0 )) ||
  die "the example suite verified nothing against $env_name: 0 of $total examples passed."
(( skipped <= MAX_SKIPS )) ||
  die "the example suite skipped $skipped of $total examples against $env_name, and only \
$MAX_SKIPS may skip. A failed setup records as SKIP, so this run verified less than it looks."

echo "$env_name: $passed of $total examples passed, $skipped skipped"
