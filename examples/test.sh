#!/usr/bin/env bash
set -uo pipefail

cleanup() { [[ "${DOCKER_UP:-false}" == "true" ]] && docker_stop; }
trap 'cleanup; exit 130' INT TERM

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
DOCKER_SERVER="http://localhost:15080"
# One budget for a local example. The previous warmup/normal split never worked:
# `t=$(get_timeout ...)` is a command substitution, so the "already warmed up" flag
# was set in a subshell and every example silently got the warmup value anyway.
LOCAL_TIMEOUT=120
# Remote examples run concurrently, so this bounds one example rather than the suite.
REMOTE_TIMEOUT=900
JOBS=8
# run.sh exits 20 when the example cannot run in that environment (no GPU, no play runner).
SKIP_EXIT=20

# Colors
RED='\033[0;31m'
GREEN='\033[0;32m'
YELLOW='\033[0;33m'
CYAN='\033[0;36m'
BOLD='\033[1m'
NC='\033[0m'

# Parse args
MODES=()
FILTER=""
FRESH=false
while [[ $# -gt 0 ]]; do
  case "$1" in
    play|simulation|stgn|prod|docker) MODES+=("$1"); shift ;;
    --filter) FILTER="$2"; shift 2 ;;
    --jobs) JOBS="$2"; shift 2 ;;
    --fresh) FRESH=true; shift ;;
    -h|--help)
      echo "Usage: $0 [play] [simulation] [stgn] [prod] [docker] [--filter <pattern>] [--jobs N] [--fresh]"
      echo ""
      echo "Each environment is run by the example's own ./run.sh, so a failure here"
      echo "reproduces with: cd examples/<name> && ./run.sh <env>"
      echo ""
      echo "Environments (default: play, simulation, stgn — 'prod' and 'docker' must be opted in):"
      echo "  play         Single process, no infrastructure"
      echo "  simulation   Full local stack"
      echo "  stgn         Staging (concurrent)"
      echo "  prod         Production (concurrent)"
      echo "  docker       Start docker-compose, run against it, tear down (concurrent)"
      echo ""
      echo "Options:"
      echo "  --filter <pattern>  Only run examples matching pattern (e.g. 'kotlin' or 'pytorch-iris')"
      echo "  --jobs N            Concurrency for remote environments (default: $JOBS)"
      echo "  --fresh             Force a full docker teardown before rebuild (default: reuse a healthy stack)"
      exit 0 ;;
    *) echo "Unknown arg: $1"; exit 1 ;;
  esac
done
[[ ${#MODES[@]} -eq 0 ]] && MODES=(play simulation stgn)

# An example is any directory that can run itself.
EXAMPLES=()
for d in "$SCRIPT_DIR"/*/; do
  name="$(basename "$d")"
  [[ -x "$d/run.sh" ]] || continue
  [[ -n "$FILTER" ]] && [[ "$name" != *"$FILTER"* ]] && continue
  EXAMPLES+=("$name")
done

if [[ ${#EXAMPLES[@]} -eq 0 ]]; then
  echo "No examples found${FILTER:+ matching '$FILTER'}"
  exit 1
fi

declare -A RESULTS

cleanup_example() { rm -rf "$SCRIPT_DIR/$1/runs"; }

# Maps a run.sh exit code to a suite status. 124 is what `timeout` reports.
classify() {
  case "$1" in
    0) echo "PASS" ;;
    "$SKIP_EXIT") echo "SKIP" ;;
    124) echo "TIMEOUT" ;;
    *) echo "FAIL" ;;
  esac
}

report() {
  local status="$1" name="$2" mode="$3" elapsed="$4" detail="${5:-}"
  case "$status" in
    PASS)    printf "  ${GREEN}PASS${NC}  %-40s %-11s %4ds\n" "$name" "$mode" "$elapsed" ;;
    FAIL)    printf "  ${RED}FAIL${NC}  %-40s %-11s %4ds  %s\n" "$name" "$mode" "$elapsed" "$detail" ;;
    TIMEOUT) printf "  ${YELLOW}TIME${NC}  %-40s %-11s %4ds\n" "$name" "$mode" "$elapsed" ;;
    SKIP)    printf "  ${CYAN}SKIP${NC}  %-40s %-11s        %s\n" "$name" "$mode" "$detail" ;;
  esac
}

# ---------------------------------------------------------------------------
# Local environments: serial, one example at a time
# ---------------------------------------------------------------------------
run_serial() {
  local mode="$1" name start end elapsed code status outfile
  for name in "${EXAMPLES[@]}"; do
    outfile=$(mktemp)
    start=$(date +%s)
    timeout --foreground "$LOCAL_TIMEOUT" "$SCRIPT_DIR/$name/run.sh" "$mode" >"$outfile" 2>&1
    code=$?
    end=$(date +%s)
    elapsed=$((end - start))
    status=$(classify "$code")
    RESULTS["$name:$mode"]="$status:$elapsed"
    report "$status" "$name" "$mode" "$elapsed" "$(tail -1 "$outfile" 2>/dev/null | cut -c1-60)"
    rm -f "$outfile"
    cleanup_example "$name"
  done
}

# ---------------------------------------------------------------------------
# Remote environments: concurrent, capped at $JOBS
# ---------------------------------------------------------------------------
run_parallel() {
  local mode="$1" name running=0 outdir
  outdir=$(mktemp -d)
  printf "  Running %d examples, %d at a time (timeout %ds each)...\n" \
    "${#EXAMPLES[@]}" "$JOBS" "$REMOTE_TIMEOUT"

  for name in "${EXAMPLES[@]}"; do
    while (( running >= JOBS )); do
      wait -n
      running=$((running - 1))
    done
    {
      s=$(date +%s)
      timeout --foreground "$REMOTE_TIMEOUT" "$SCRIPT_DIR/$name/run.sh" "$mode" \
        >"$outdir/$name.log" 2>&1
      c=$?
      e=$(date +%s)
      printf '%s %s\n' "$c" "$((e - s))" >"$outdir/$name.res"
      # Printed from the child so progress is live; one printf is atomic enough.
      report "$(classify "$c")" "$name" "$mode" "$((e - s))" \
        "$(tail -1 "$outdir/$name.log" 2>/dev/null | cut -c1-60)"
      cleanup_example "$name"
    } &
    running=$((running + 1))
  done
  wait

  for name in "${EXAMPLES[@]}"; do
    local code=1 elapsed=0
    if [[ -f "$outdir/$name.res" ]]; then
      read -r code elapsed <"$outdir/$name.res"
    fi
    RESULTS["$name:$mode"]="$(classify "$code"):$elapsed"
  done
  rm -rf "$outdir"
}

# ---------------------------------------------------------------------------
# Docker compose lifecycle
# ---------------------------------------------------------------------------
DOCKER_UP=false
# agent-hive, driver, assigner, executor, artifact-storage, temporal-server
HEALTHY_MIN=6

docker_start() {
  printf "  Starting docker compose...\n"
  cd "$REPO_ROOT"

  # Singleton local env: the stack uses fixed host ports + shared names, so only one IFED compose
  # stack can run at a time. Stop any OTHER running IFED stack (e.g. a sibling worktree) first.
  local self="${COMPOSE_PROJECT_NAME:-$(basename "$REPO_ROOT" | tr '[:upper:]' '[:lower:]' | tr -cd 'a-z0-9_-')}"
  local others
  others=$(docker ps --format '{{.Label "com.docker.compose.project"}}' 2>/dev/null \
    | sort -u | grep -E '^ifed' | grep -vx "$self" || true)
  for p in $others; do
    printf "  stopping conflicting IFED stack: %s\n" "$p"
    docker compose -p "$p" down --remove-orphans >/dev/null 2>&1 || true
  done

  # Reuse a healthy current stack (skip teardown) unless --fresh; up --build still rebuilds changed images.
  local healthy_now
  healthy_now=$(docker compose ps --format json 2>/dev/null | grep -c '"healthy"' || true)
  if [[ "$FRESH" == "true" || "$healthy_now" -lt "$HEALTHY_MIN" ]]; then
    docker compose down --remove-orphans >/dev/null 2>&1 || true
    sleep 2
  fi
  # Fail fast on a build failure — never fall through to the warmup loop, which would silently
  # start the last-built (stale) images and let a broken rebuild masquerade as a pass.
  if ! docker compose up --build -d >/tmp/ifed_compose_up.log 2>&1; then
    printf "  ${RED}docker compose up --build failed (not falling back to stale images):${NC}\n"
    tail -20 /tmp/ifed_compose_up.log | sed 's/^/    /'
    return 1
  fi

  printf "  Waiting for services..."
  # cold start of the full stack (build + JVM + temporal DB init) can exceed 3min under load
  local deadline=$(($(date +%s) + 420))
  while [[ $(date +%s) -lt $deadline ]]; do
    local healthy
    healthy=$(docker compose ps --format json 2>/dev/null \
      | grep -c '"healthy"' || true)
    if [[ "$healthy" -ge "$HEALTHY_MIN" ]]; then
      printf " ready\n"
      DOCKER_UP=true
      export IFED_STORAGE_TYPE=http
      export IFED_STORAGE_HTTP_ENDPOINT=http://localhost:15003
      export DOCKER_SERVER
      return 0
    fi
    docker compose up -d >/dev/null 2>&1 || true
    printf "."
    sleep 3
  done

  printf " ${RED}timed out${NC}\n"
  docker compose ps 2>&1 | sed 's/^/    /'
  docker compose logs --tail=5 2>&1 | sed 's/^/    /'
  return 1
}

docker_stop() {
  if [[ "$DOCKER_UP" == "true" ]]; then
    printf "\n  Tearing down docker compose...\n"
    cd "$REPO_ROOT"
    docker compose down >/dev/null 2>&1
    DOCKER_UP=false
    unset IFED_STORAGE_TYPE IFED_STORAGE_HTTP_ENDPOINT
  fi
}

# ---------------------------------------------------------------------------
# Main
# ---------------------------------------------------------------------------
echo ""
printf "${BOLD}IFED Examples Test Suite${NC}\n"
printf "Environments: %s\n" "${MODES[*]}"
printf "Examples: %d\n" "${#EXAMPLES[@]}"
printf "Timeouts: local=%ds/example, remote=%ds/example (%d concurrent)\n\n" \
  "$LOCAL_TIMEOUT" "$REMOTE_TIMEOUT" "$JOBS"

for mode in "${MODES[@]}"; do
  printf "${BOLD}── %s ──${NC}\n" "$mode"
  case "$mode" in
    docker)
      if [[ "$DOCKER_UP" != "true" ]] && ! docker_start; then
        # Stack didn't come up: record docker as an ERROR for every example so it
        # surfaces in the summary and fails the suite, rather than a silent skip.
        for name in "${EXAMPLES[@]}"; do RESULTS["$name:docker"]="ERROR:0"; done
        echo ""
        continue
      fi
      run_parallel docker
      # Don't let docker_start's local-storage override leak into later modes (e.g. stgn).
      unset IFED_STORAGE_TYPE IFED_STORAGE_HTTP_ENDPOINT
      ;;
    stgn|prod) run_parallel "$mode" ;;
    *)         run_serial "$mode" ;;
  esac
  echo ""
done

docker_stop

# ---------------------------------------------------------------------------
# Summary
# ---------------------------------------------------------------------------
echo ""
printf "${BOLD}═══ Summary ═══${NC}\n\n"

printf "%-40s" "Example"
for mode in "${MODES[@]}"; do
  printf "  %-14s" "$mode"
done
echo ""
printf "%-40s" "$(printf '%0.s─' {1..39})"
for mode in "${MODES[@]}"; do
  printf "  %-14s" "──────────────"
done
echo ""

pass=0 fail=0 timed=0 skip=0 errored=0
for name in "${EXAMPLES[@]}"; do
  printf "%-40s" "$name"
  for mode in "${MODES[@]}"; do
    entry="${RESULTS[$name:$mode]:-SKIP:0}"
    status="${entry%%:*}"
    secs="${entry##*:}"
    case "$status" in
      PASS)    printf "  ${GREEN}%-6s${NC} %4ds  " "PASS" "$secs"; pass=$((pass + 1)) ;;
      FAIL)    printf "  ${RED}%-6s${NC} %4ds  " "FAIL" "$secs"; fail=$((fail + 1)) ;;
      TIMEOUT) printf "  ${YELLOW}%-6s${NC} %4ds  " "TIME" "$secs"; timed=$((timed + 1)) ;;
      SKIP)    printf "  ${CYAN}%-6s${NC}        " "SKIP"; skip=$((skip + 1)) ;;
      ERROR)   printf "  ${RED}%-6s${NC}        " "ERROR"; errored=$((errored + 1)) ;;
    esac
  done
  echo ""
done

echo ""
total=$((pass + fail + timed + errored))
printf "${BOLD}Total: %d passed, %d failed, %d timeout, %d error, %d skipped (out of %d)${NC}\n" \
  "$pass" "$fail" "$timed" "$errored" "$skip" "$((total + skip))"

[[ $fail -eq 0 && $timed -eq 0 && $errored -eq 0 ]] && exit 0 || exit 1
