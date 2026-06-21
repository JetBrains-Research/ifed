#!/usr/bin/env bash
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
REPO_ROOT="$SCRIPT_DIR"

RED='\033[0;31m'
GREEN='\033[0;32m'
BOLD='\033[1m'
NC='\033[0m'

FAST=false
while [[ $# -gt 0 ]]; do
  case "$1" in
    --fast) FAST=true; shift ;;
    -h|--help)
      echo "Usage: $0 [--fast]"
      echo ""
      echo "  (no args)  Run ALL tests: Kotlin (incl. Docker + PyTorch E2E),"
      echo "             Python SDK, and examples (test simulation docker)."
      echo "  --fast     Run only fast tests: ./gradlew test"
      echo "             (no Docker, no Python, no examples)."
      exit 0 ;;
    *) echo "Unknown arg: $1"; echo "Try: $0 --help"; exit 1 ;;
  esac
done

cd "$REPO_ROOT"

# Fast path: the Docker-free Gradle tier only.
if [[ "$FAST" == "true" ]]; then
  printf "%bRunning fast tests (no Docker)...%b\n" "$BOLD" "$NC"
  exec ./gradlew test
fi

# ---- ALL mode ----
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

# Docker backs both the Kotlin Docker tier and the examples docker mode.
if ! docker info >/dev/null 2>&1; then
  printf "%bDocker is not running.%b Start Docker and retry, or use --fast.\n" "$RED" "$NC"
  exit 1
fi

SHIM_DIR=""
cleanup() { [[ -n "$SHIM_DIR" ]] && rm -rf "$SHIM_DIR"; }
trap cleanup EXIT

# Build the working-tree ifed CLI and shim it onto PATH so the examples test
# the current sources, not the installed channel binary.
build_ifed() {
  ./gradlew :tool:shadowJar || return 1
  local jars=("$REPO_ROOT"/tool/build/libs/tool-*-all.jar)
  local jar="${jars[0]}"
  [[ -f "$jar" ]] || { echo "tool shadow jar not found"; return 1; }
  SHIM_DIR="$(mktemp -d)"
  printf '#!/usr/bin/env bash\nexec java -jar "%s" "$@"\n' "$jar" > "$SHIM_DIR/ifed"
  chmod +x "$SHIM_DIR/ifed"
  export PATH="$SHIM_DIR:$PATH"
}

run_examples() {
  if [[ -z "$SHIM_DIR" ]]; then
    printf "%bSkipping examples: ifed CLI build failed.%b\n" "$RED" "$NC"
    return 1
  fi
  if [[ ! -f "$REPO_ROOT/temporal/certs/ca.cert" ]]; then
    printf "%bMissing temporal/certs/ca.cert%b (needed for the docker stack). See docs/deploy/tls.md.\n" "$RED" "$NC"
    return 1
  fi
  "$REPO_ROOT/examples/test.sh" test simulation docker
}

# cleanTest + --no-build-cache forces real execution (integration tests have untracked inputs).
phase "Kotlin tests" ./gradlew cleanTest test -Pinclude.docker -Pinclude.pytorch -Pinclude.slow --no-build-cache
# Python SDK tests: builds the native bridge + syncs the venv first.
phase "Python SDK tests" make -C engine/pytorch/python build-native sync test
phase "Build ifed CLI" build_ifed
phase "Examples (test simulation docker)" run_examples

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
