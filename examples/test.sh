#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
STGN_SERVER="https://stgn.ifed.jbf.app"
WARMUP_TIMEOUT=120
NORMAL_TIMEOUT=30

# Examples that need pre-setup
SAFETENSORS_DIR="$SCRIPT_DIR/pytorch-safetensors"
PARQUET_LOCAL_DIR="$SCRIPT_DIR/pytorch-parquet-local"
IFED_STORE_DIR="$SCRIPT_DIR/pytorch-ifed-store"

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
while [[ $# -gt 0 ]]; do
  case "$1" in
    test|simulation|stgn) MODES+=("$1"); shift ;;
    --filter) FILTER="$2"; shift 2 ;;
    -h|--help)
      echo "Usage: $0 [test] [simulation] [stgn] [--filter <pattern>]"
      echo ""
      echo "Modes (default: all three):"
      echo "  test         Run ifed task test for each example"
      echo "  simulation   Run ifed task run (local simulation)"
      echo "  stgn         Run ifed task run --server $STGN_SERVER"
      echo ""
      echo "Options:"
      echo "  --filter <pattern>  Only run examples matching pattern (e.g. 'kotlin' or 'pytorch-iris')"
      exit 0 ;;
    *) echo "Unknown arg: $1"; exit 1 ;;
  esac
done
[[ ${#MODES[@]} -eq 0 ]] && MODES=(test simulation stgn)

# Collect examples
EXAMPLES=()
for d in "$SCRIPT_DIR"/*/; do
  name="$(basename "$d")"
  [[ -f "$d/type" ]] || continue
  [[ -n "$FILTER" ]] && [[ "$name" != *"$FILTER"* ]] && continue
  EXAMPLES+=("$name")
done

if [[ ${#EXAMPLES[@]} -eq 0 ]]; then
  echo "No examples found${FILTER:+ matching '$FILTER'}"
  exit 1
fi

# Results storage: results[example:mode]="status:seconds"
declare -A RESULTS

# Setup helpers
setup_example() {
  local name="$1"
  case "$name" in
    pytorch-safetensors)
      if [[ ! -f "$SAFETENSORS_DIR/iris.safetensors" ]]; then
        local venv_python="$HOME/.ifed/pytorch/venv/bin/python3"
        if [[ -x "$venv_python" ]]; then
          (cd "$SAFETENSORS_DIR" && "$venv_python" create_data.py >/dev/null 2>&1)
        else
          echo "SKIP (no venv python for create_data.py)"
          return 1
        fi
      fi ;;
    pytorch-parquet-local)
      if [[ ! -f "$PARQUET_LOCAL_DIR/iris.parquet" ]]; then
        curl -sL -o "$PARQUET_LOCAL_DIR/iris.parquet" \
          'https://huggingface.co/datasets/hitorilabs/iris/resolve/main/data/train-00000-of-00001-e6f8777399c691a5.parquet' 2>/dev/null || {
            echo "SKIP (curl failed)"
            return 1
          }
      fi ;;
    pytorch-ifed-store)
      if [[ ! -d "$IFED_STORE_DIR/datasets" ]]; then
        (cd "$IFED_STORE_DIR" && ifed data store datasets.yaml >/dev/null 2>&1) || {
          echo "SKIP (ifed data store failed)"
          return 1
        }
      fi ;;
  esac
  return 0
}

cleanup_example() {
  local name="$1"
  rm -rf "$SCRIPT_DIR/$name/runs"
}

# Determine timeout: first run in each mode gets warmup
declare -A MODE_FIRST
for mode in "${MODES[@]}"; do MODE_FIRST[$mode]=true; done

get_timeout() {
  local mode="$1"
  if [[ "${MODE_FIRST[$mode]}" == "true" ]]; then
    MODE_FIRST[$mode]=false
    echo "$WARMUP_TIMEOUT"
  else
    echo "$NORMAL_TIMEOUT"
  fi
}

# Run a single example in a mode
run_one() {
  local name="$1" mode="$2"
  local t
  t=$(get_timeout "$mode")
  local start end elapsed status output

  cd "$SCRIPT_DIR/$name"

  start=$(date +%s)
  case "$mode" in
    test)
      output=$(timeout "$t" ifed task test . 2>&1) && status="PASS" || {
        [[ $? -eq 124 ]] && status="TIMEOUT" || status="FAIL"
      } ;;
    simulation)
      output=$(timeout "$t" ifed task run . 2>&1)
      if echo "$output" | grep -q "Task completed"; then status="PASS"
      elif [[ $? -eq 124 ]] || echo "$output" | grep -q "^$"; then status="TIMEOUT"
      else status="FAIL"
      fi ;;
    stgn)
      output=$(timeout "$t" ifed task run --server "$STGN_SERVER" . 2>&1)
      if echo "$output" | grep -q "Task completed"; then status="PASS"
      elif [[ $? -eq 124 ]] || echo "$output" | grep -q "^$"; then status="TIMEOUT"
      else status="FAIL"
      fi ;;
  esac
  end=$(date +%s)
  elapsed=$((end - start))

  cleanup_example "$name"
  RESULTS["$name:$mode"]="$status:$elapsed"

  # Print live
  case "$status" in
    PASS)    printf "  ${GREEN}PASS${NC}  %-40s %s  %3ds\n" "$name" "$mode" "$elapsed" ;;
    FAIL)    printf "  ${RED}FAIL${NC}  %-40s %s  %3ds\n" "$name" "$mode" "$elapsed" ;;
    TIMEOUT) printf "  ${YELLOW}TIME${NC}  %-40s %s  %3ds\n" "$name" "$mode" "$elapsed" ;;
    SKIP)    printf "  ${CYAN}SKIP${NC}  %-40s %s  %3ds\n" "$name" "$mode" "$elapsed" ;;
  esac
}

# Skip rules
should_skip() {
  local name="$1" mode="$2"
  # pytorch-gpu: skip on staging (no GPU on staging infra)
  [[ "$name" == "pytorch-gpu" && "$mode" == "stgn" ]] && return 0
  return 1
}

# Main
echo ""
printf "${BOLD}IFED Examples Test Suite${NC}\n"
printf "Modes: %s\n" "${MODES[*]}"
printf "Examples: %d\n" "${#EXAMPLES[@]}"
printf "Warmup timeout: %ds, normal: %ds\n\n" "$WARMUP_TIMEOUT" "$NORMAL_TIMEOUT"

for mode in "${MODES[@]}"; do
  printf "${BOLD}── %s ──${NC}\n" "$mode"
  for name in "${EXAMPLES[@]}"; do
    if should_skip "$name" "$mode"; then
      RESULTS["$name:$mode"]="SKIP:0"
      printf "  ${CYAN}SKIP${NC}  %-40s %s\n" "$name" "$mode"
      continue
    fi
    if ! setup_output=$(setup_example "$name"); then
      RESULTS["$name:$mode"]="SKIP:0"
      printf "  ${CYAN}SKIP${NC}  %-40s %s  (%s)\n" "$name" "$mode" "$setup_output"
      continue
    fi
    run_one "$name" "$mode"
  done
  echo ""
done

# Summary
echo ""
printf "${BOLD}═══ Summary ═══${NC}\n\n"

# Header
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

pass=0 fail=0 timed=0 skip=0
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
    esac
  done
  echo ""
done

echo ""
total=$((pass + fail + timed))
printf "${BOLD}Total: %d passed, %d failed, %d timeout, %d skipped (out of %d)${NC}\n" \
  "$pass" "$fail" "$timed" "$skip" "$((total + skip))"

# Exit code
[[ $fail -eq 0 && $timed -eq 0 ]] && exit 0 || exit 1
