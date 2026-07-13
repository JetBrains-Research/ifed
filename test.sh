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
Usage: ./test.sh [<tier> ...]

With no tier, runs the fast local set: --tiny --small --medium (no big CLI, no Docker).

Heaviness tiers (exclusive — each runs ONLY its own set; pass several to chain):

  --all     Everything: --tiny --small --medium --big --huge (Docker required for --huge).
  --tiny    Tier A pure-unit tests + the ./version engine tests (versions/test_*.py). No venv/libtorch/Docker. Fastest.
  --small   Tier B light I/O + all PyTorch tests (uv venv + libtorch). No Docker.
  --medium  Tier C sandbox / process isolation (libtorch, no venv). No Docker.
  --big     Slow full-CLI end-to-end tests (uv venv + libtorch). No Docker.
  --huge    Tier E Docker/Testcontainers, plus Python SDK tests and examples.
            Requires a running Docker daemon.

Examples:
  ./test.sh                        # default: tiny + small + medium
  ./test.sh --tiny                 # instant smoke check
  ./test.sh --all                  # the whole suite
EOF
}

declare -a TIERS=()
while [[ $# -gt 0 ]]; do
  case "$1" in
    --tiny|--small|--medium|--big|--huge) TIERS+=("${1#--}"); shift ;;
    --all) TIERS+=(tiny small medium big huge); shift ;;
    -h|--help) usage; exit 0 ;;
    *) echo "Unknown arg: $1"; echo; usage; exit 1 ;;
  esac
done

# No tier given: the fast local set (no big CLI, no Docker).
if [[ ${#TIERS[@]} -eq 0 ]]; then
  TIERS=(tiny small medium)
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

# The Docker tier additionally drives the Python SDK suite and the examples,
# which all require a running Docker daemon.
run_huge() {
  if ! docker info >/dev/null 2>&1; then
    printf "%bDocker is not running.%b Start Docker and retry.\n" "$RED" "$NC"
    return 1
  fi
  # cleanTest + --no-build-cache forces real execution (integration tests have untracked inputs).
  phase "Kotlin tests (huge/Docker)" ./gradlew cleanTest test -Pifed.tier=huge --no-build-cache
  phase "Python SDK tests" make -C engine/pytorch/python build-native sync test
  phase "Build ifed CLI" build_ifed
  phase "Examples (test simulation docker)" run_examples
}

for tier in "${TIERS[@]}"; do
  case "$tier" in
    huge) run_huge ;;
    tiny)
      phase "Kotlin tests (tiny)" ./gradlew test "-Pifed.tier=tiny"
      # ./version engine: pure-python unit tests + the Gradle surface-probe integration test (no venv/native/docker).
      # Component-owned probe tests live with their components (api-gate here; the pytorch-sdk probe test runs under
      # the --huge python suite; the kotlin/pytorch wire probes are Gradle tasks covered by the gradle tests).
      phase "version engine unit tests" python3 versions/test_cli.py
      phase "api-gate probe test" python3 api-gate/test_version_probe.py
      phase "version surface-probe test" python3 versions/test_surface.py
      ;;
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
