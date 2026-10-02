#!/usr/bin/env bash
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
REPO_ROOT="$SCRIPT_DIR"

RED='\033[0;31m'
GREEN='\033[0;32m'
BOLD='\033[1m'
NC='\033[0m'

usage() {
  cat <<'EOF'
Usage: ./test.sh <tier> [<tier> ...]

Heaviness tiers (exclusive — each runs ONLY its own set; pass several to chain):

  --tiny    Tier A pure-unit tests. No venv, no libtorch, no Docker. Fastest.
  --small   Tier B light I/O + Kotlin PyTorch tests (uv venv + libtorch). No Docker.
  --medium  Tier C sandbox / process isolation (libtorch, no venv). No Docker.
  --big     Slow full-CLI end-to-end tests (uv venv + libtorch). No Docker.
  --sdk     Python SDK tests (uv venv + libtorch). No Docker.
  --huge    Tier E Docker/Testcontainers and examples.
            Requires a running Docker daemon.

Examples:
  ./test.sh --tiny                 # instant smoke check
  ./test.sh --small --medium       # PyTorch + sandbox
  ./test.sh --tiny --small --medium --big --sdk --huge   # the whole suite
EOF
}

declare -a TIERS=()
while [[ $# -gt 0 ]]; do
  case "$1" in
    --tiny|--small|--medium|--big|--sdk|--huge) TIERS+=("${1#--}"); shift ;;
    -h|--help) usage; exit 0 ;;
    *) echo "Unknown arg: $1"; echo; usage; exit 1 ;;
  esac
done

if [[ ${#TIERS[@]} -eq 0 ]]; then
  echo "No tier selected."; echo; usage; exit 1
fi

cd "$REPO_ROOT"

declare -a NAMES=() CODES=()

phase() {
  local name="$1"; shift
  printf "\n%b── %s ──%b\n" "$BOLD" "$name" "$NC"
  "$@"
  local rc=$?
  NAMES+=("$name"); CODES+=("$rc")
  if [[ $rc -eq 0 ]]; then
    printf "%b✓ %s%b\n" "$GREEN" "$name" "$NC"
  else
    printf "%b✗ %s (exit %d)%b\n" "$RED" "$name" "$rc" "$NC"
  fi
  return "$rc"
}

# examples/test.sh builds the working-tree CLI, SDK wheels and agent bridge itself, so
# it behaves the same whether invoked from here or directly.
run_examples() {
  if [[ ! -f "$REPO_ROOT/temporal/certs/ca.cert" ]]; then
    printf "%bMissing temporal/certs/ca.cert%b (needed for the docker stack). See docs/deploy/tls.md.\n" "$RED" "$NC"
    return 1
  fi
  "$REPO_ROOT/examples/test.sh" test simulation docker --smoke
}

# The huge tier covers Docker tests and the example stack.
run_huge() {
  if ! docker info >/dev/null 2>&1; then
    printf "%bDocker is not running.%b Start Docker and retry.\n" "$RED" "$NC"
    return 1
  fi
  # cleanTest + --no-build-cache forces real execution (integration tests have untracked inputs).
  phase "Kotlin tests (huge/Docker)" ./gradlew cleanTest test -Pifed.tier=huge --no-build-cache
  phase "Examples (smoke set: test simulation docker)" run_examples
}

for tier in "${TIERS[@]}"; do
  case "$tier" in
    huge) run_huge ;;
    sdk) phase "Python SDK tests" make -C engine/pytorch/python build-native sync test ;;
    tiny) phase "Kotlin tests (tiny)" ./gradlew :buildSrc:test test -Pifed.tier=tiny ;;
    *) phase "Kotlin tests ($tier)" ./gradlew test "-Pifed.tier=$tier" ;;
  esac
done

# ---- Summary ----
printf "\n%b═══ Summary ═══%b\n" "$BOLD" "$NC"
fail=0
for i in "${!NAMES[@]}"; do
  if [[ "${CODES[$i]}" -eq 0 ]]; then
    printf "  %bPASS%b  %s\n" "$GREEN" "$NC" "${NAMES[$i]}"
  else
    printf "  %bFAIL%b  %s (exit %d)\n" "$RED" "$NC" "${NAMES[$i]}" "${CODES[$i]}"
    fail=1
  fi
done

if [[ $fail -eq 0 ]]; then
  printf "\n%bAll phases passed.%b\n" "$GREEN" "$NC"
  exit 0
else
  printf "\n%bSome phases failed.%b\n" "$RED" "$NC"
  exit 1
fi
