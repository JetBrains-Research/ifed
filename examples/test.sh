#!/usr/bin/env bash
set -uo pipefail

TEMP_DIRS=()
cleanup() {
  [[ "${DOCKER_UP:-false}" == "true" ]] && docker_stop
  for d in ${TEMP_DIRS[@]+"${TEMP_DIRS[@]}"}; do rm -rf "$d"; done
}
trap 'cleanup; exit 130' INT TERM

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"

DOCKER_SERVER="http://localhost:15080"
WARMUP_TIMEOUT=120
NORMAL_TIMEOUT=30
# run.sh protocol: this exit code means "this mode does not apply to me" -> SKIP, not FAIL.
MODE_NOT_APPLICABLE=63
REMOTE_POLL_INTERVAL=5
# Global poll cap (× example count); loop exits early when all finish, so a generous cap only aids slow-but-progressing pytorch tasks on 1-node staging.
REMOTE_PER_TASK_TIMEOUT=120
# Submission budget per example: an example that drives its own iterations runs them here.
: "${REMOTE_SUBMIT_TIMEOUT:=600}"
# Stuck submits in a row before giving up: a broken server costs the full budget per example.
: "${REMOTE_MAX_STUCK_SUBMITS:=3}"
# What --smoke, stgn and prod run: one example per engine, both free of external data.
SMOKE_EXAMPLES=(kotlin-counter pytorch-text-session)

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
SMOKE=false
while [[ $# -gt 0 ]]; do
  case "$1" in
    test|simulation|stgn|prod|docker) MODES+=("$1"); shift ;;
    --filter) FILTER="$2"; shift 2 ;;
    --fresh) FRESH=true; shift ;;
    --smoke) SMOKE=true; shift ;;
    -h|--help)
      echo "Usage: $0 [test] [simulation] [stgn] [prod] [docker] [--filter <pattern>] [--fresh] [--smoke]"
      echo ""
      echo "Modes (default: test, simulation; remote targets must be opted in):"
      echo "  test         Run Python scripts locally / Kotlin task play"
      echo "  simulation   Run against a local server and agents"
      echo "  stgn         Run ifed task run on staging (parallel, polled)"
      echo "  prod         Run ifed task run on production (parallel, polled)"
      echo "  docker       Start docker-compose, run tasks against it, tear down"
      echo ""
      echo "Options:"
      echo "  --filter <pattern>  Only run examples matching pattern (e.g. 'kotlin' or 'pytorch-iris')"
      echo "  --fresh             Force a full docker teardown before rebuild (default: reuse a healthy stack)"
      echo "  --smoke             Run only the smoke set (${SMOKE_EXAMPLES[*]}) in every mode;"
      echo "                      stgn and prod always do, with or without the flag"
      echo ""
      echo "Env:"
      echo "  IFED_LOCAL_SDK      true: build this checkout for every mode; false: never build."
      echo "                      Default: build for test/simulation/docker, use the published"
      echo "                      CLI and index wheels for stgn/prod."
      echo "  IFED_STGN_SERVER    Staging URL, required for stgn mode."
      echo "  IFED_PROD_SERVER    Production URL, required for prod mode."
      echo "  DOCKER_BUILD_TIMEOUT  Seconds allowed for the image build (default 2700)."
      echo "  IFED_COMPOSE_PREBUILT  true: use images already built by CI; missing images fail."
      exit 0 ;;
    *) echo "Unknown arg: $1"; exit 1 ;;
  esac
done
[[ ${#MODES[@]} -eq 0 ]] && MODES=(test simulation)
for mode in "${MODES[@]}"; do
  case "$mode" in
    stgn) : "${IFED_STGN_SERVER:?Set IFED_STGN_SERVER for stgn mode}" ;;
    prod) : "${IFED_PROD_SERVER:?Set IFED_PROD_SERVER for prod mode}" ;;
  esac
done

# Which ifed the examples run against depends on the mode: a local mode has no deployed
# service to disagree with, so it tests this checkout; stgn and prod test what is published
# to their channel, which is what the services there were built from. IFED_LOCAL_SDK=true
# forces the working tree everywhere (an unreleased SDK against staging), false never builds.
TOOL_BASE_URL="https://packages.jetbrains.team/files/p/fed/fedor/ifed/tool"
ORIG_PATH="$PATH"
ORIG_UV_INDEX="${UV_INDEX:-}"
ORIG_UV_OVERRIDE="${UV_OVERRIDE:-}"
PYTORCH_CPU_INDEX="https://download.pytorch.org/whl/cpu"
PYPI_INDEX="https://pypi.org/simple"
LOCAL_UV_INDEX="$PYTORCH_CPU_INDEX $PYPI_INDEX"
LOCAL_TREE_READY=false
declare -A CHANNEL_DIR=() CHANNEL_VER=()

tests_working_tree() {
  case "${IFED_LOCAL_SDK:-}" in
    true) return 0 ;;
    false) return 1 ;;
  esac
  case "$1" in stgn | prod) return 1 ;; *) return 0 ;; esac
}

# A venv this misses is built by the CLI instead, inside a timed run and against the published
# wheels: a cold torch sync then reads as the example timing out.
planned_from_working_tree() {
  local name="$1" mode
  for mode in "${MODES[@]}"; do
    [[ -n "${PLANNED[$name:$mode]:-}" ]] && tests_working_tree "$mode" && return 0
  done
  return 1
}

# Examples pin published ifed versions, so they resolve the last release rather than this
# checkout — and an unreleased version cannot resolve at all. Build the wheels and point uv
# at them. Covers the task venvs and the local simulation executor venv, which uv also resolves.
prepare_working_tree() {
  [[ "$LOCAL_TREE_READY" == "true" ]] && return 0
  LOCAL_TREE_READY=true
  # `ifed` on PATH is whatever the developer installed, whose baked catalog is a
  # released version: a working-tree task then fails validation against it. Shim the
  # jar we just built, so the CLI and the SDK come from the same tree.
  if "$REPO_ROOT/gradlew" -p "$REPO_ROOT" :tool:shadowJar -q --console=plain >/tmp/ifed_cli.log 2>&1; then
    jar=$(ls "$REPO_ROOT"/tool/build/libs/tool-*-all.jar 2>/dev/null | head -1)
    if [[ -f "$jar" ]]; then
      LOCAL_SHIM_DIR=$(mktemp -d)
      TEMP_DIRS+=("$LOCAL_SHIM_DIR")
      # -jar, not -classpath: the manifest carries the Add-Opens the CLI needs
      printf '#!/usr/bin/env bash\nexec java -jar "%s" "$@"\n' "$jar" > "$LOCAL_SHIM_DIR/ifed"
      chmod +x "$LOCAL_SHIM_DIR/ifed"
    else
      # a build that succeeds without leaving a jar means someone else cleaned tool/build (a
      # concurrent gradle run): unsaid, the suite silently grades the released CLI instead
      printf "${YELLOW}Warning:${NC} no CLI jar after a successful build, using the installed one. Is another gradle build running?\n"
    fi
  else
    printf "${YELLOW}Warning:${NC} ifed CLI build failed, using the installed one. See /tmp/ifed_cli.log\n"
  fi
  if make -C "$REPO_ROOT/engine/pytorch/python" wheels-pure wheel-native-host >/tmp/ifed_wheels.log 2>&1; then
    LOCAL_FIND_LINKS="$REPO_ROOT/engine/pytorch/python/dist"
    # Same build also produced the agent bridge. Without this, simulated agents try to
    # fetch it from the release channel and FEDERATE hangs instead of failing.
    LOCAL_BRIDGE_PATH="$REPO_ROOT/engine/pytorch/agent/build/native-libs"
    # A lock resolved against published versions pins away the wheels just built, so drop it.
    rm -f "$SCRIPT_DIR"/*/uv.lock
    # A rebuilt wheel keeps its version, so uv leaves an already-installed ifed alone and the
    # examples keep testing the published SDK. Reinstall the three ifed packages in every venv
    # that already exists, and create the ones the planned examples are still missing.
    for project in "$SCRIPT_DIR"/*/ "$SCRIPT_DIR"/*/*/; do
      [[ -f "$project/pyproject.toml" ]] || continue
      [[ -d "$project/.venv" ]] || planned_from_working_tree "$(basename "$project")" || continue
      UV_INDEX="$LOCAL_UV_INDEX" UV_FIND_LINKS="$LOCAL_FIND_LINKS" uv sync --project "$project" -q \
        --reinstall-package ifed --reinstall-package ifed-server-abi \
        --reinstall-package ifed-agent-abi >>/tmp/ifed_wheels.log 2>&1 ||
        printf "${YELLOW}Warning:${NC} uv sync failed for %s. See /tmp/ifed_wheels.log\n" "$(basename "$project")"
    done
  else
    printf "${YELLOW}Warning:${NC} SDK wheel build failed, examples will resolve published versions. See /tmp/ifed_wheels.log\n"
  fi
}

# The channel's own CLI, unpacked next to nothing: never touches the developer's install.
prepare_published_cli() {
  local ch="$1" ver dir
  [[ -n "${CHANNEL_DIR[$ch]:-}" ]] && return 0
  ver=$(curl -fsSL "$TOOL_BASE_URL/$ch/latest.txt" 2>/dev/null | tr -d '[:space:]')
  if [[ -z "$ver" ]]; then
    printf "${YELLOW}Warning:${NC} cannot read latest version of channel '%s', using the installed CLI\n" "$ch"
    return 1
  fi
  dir=$(mktemp -d)
  TEMP_DIRS+=("$dir")
  if ! curl -fsSL "$TOOL_BASE_URL/$ch/$ver/ifed.tar.gz" | tar -xzf - -C "$dir" --strip-components=1; then
    printf "${YELLOW}Warning:${NC} cannot download CLI %s from channel '%s', using the installed one\n" "$ver" "$ch"
    return 1
  fi
  chmod +x "$dir/ifed"
  CHANNEL_DIR[$ch]="$dir"
  CHANNEL_VER[$ch]="$ver"
}

activate_mode() {
  local mode="$1" ch
  PATH="$ORIG_PATH"
  unset UV_FIND_LINKS IFED_BRIDGE_PATH
  if [[ -n "$ORIG_UV_OVERRIDE" ]]; then export UV_OVERRIDE="$ORIG_UV_OVERRIDE"; else unset UV_OVERRIDE; fi
  if [[ -n "$ORIG_UV_INDEX" ]]; then export UV_INDEX="$ORIG_UV_INDEX"; else unset UV_INDEX; fi
  if tests_working_tree "$mode"; then
    export UV_INDEX="$LOCAL_UV_INDEX"
    # The CLI jar and the SDK wheels take minutes to build, so say so before going quiet.
    [[ "$LOCAL_TREE_READY" == "true" ]] || printf "  Building the working-tree CLI and SDK wheels...\n"
    prepare_working_tree
    [[ -n "${LOCAL_SHIM_DIR:-}" ]] && PATH="$LOCAL_SHIM_DIR:$PATH"
    if [[ -n "${LOCAL_FIND_LINKS:-}" ]]; then
      export UV_FIND_LINKS="$LOCAL_FIND_LINKS" IFED_BRIDGE_PATH="$LOCAL_BRIDGE_PATH"
    fi
    printf "  ifed: working tree\n"
  elif [[ "$mode" == stgn && -n "${IFED_CANDIDATE_WHEELS:-}" ]]; then
    python3 "$REPO_ROOT/script/ci/candidate-wheels.py" "$IFED_CANDIDATE_WHEELS" > "$IFED_CANDIDATE_WHEELS/overrides.txt" || return 1
    export UV_OVERRIDE="$IFED_CANDIDATE_WHEELS/overrides.txt"
    export UV_FIND_LINKS="$IFED_CANDIDATE_WHEELS"
    export UV_INDEX="$PYTORCH_CPU_INDEX $PYPI_INDEX"
    prepare_published_cli stgn || return 1
    PATH="${CHANNEL_DIR[stgn]}:$PATH"
    printf "  ifed: staging CLI, candidate SDK wheels\n"
  else
    ch=$([[ "$mode" == "prod" ]] && echo stable || echo "$mode")
    if prepare_published_cli "$ch"; then
      PATH="${CHANNEL_DIR[$ch]}:$PATH"
      printf "  ifed: published %s (channel %s), SDK from the index\n" "${CHANNEL_VER[$ch]}" "$ch"
    fi
  fi
  export PATH
}

# Collect examples
EXAMPLES=()
for d in "$SCRIPT_DIR"/*/; do
  name="$(basename "$d")"
  # A `type` file marks a task directory; an example that is not one ships a run.sh instead.
  [[ -f "$d/type" || -x "$d/run.sh" ]] || continue
  [[ -n "$FILTER" ]] && [[ "$name" != *"$FILTER"* ]] && continue
  EXAMPLES+=("$name")
done

if [[ ${#EXAMPLES[@]} -eq 0 ]]; then
  echo "No examples found${FILTER:+ matching '$FILTER'}"
  exit 1
fi

# A renamed smoke example would otherwise leave a smoke mode with nothing to run, and green.
for name in "${SMOKE_EXAMPLES[@]}"; do
  [[ -d "$SCRIPT_DIR/$name" ]] || { echo "Smoke example not found: $name"; exit 1; }
done

# Which examples each mode runs. Checking a deployment takes one example per engine; the
# full matrix belongs to the local modes, which are cheap and need no fleet.
declare -A PLANNED=()
for mode in "${MODES[@]}"; do
  smoke=false
  # --filter already names the examples to run, so it wins over the smoke set.
  [[ -z "$FILTER" && ( "$SMOKE" == "true" || "$mode" == "stgn" || "$mode" == "prod" ) ]] && smoke=true
  for name in "${EXAMPLES[@]}"; do
    [[ "$smoke" == "true" && " ${SMOKE_EXAMPLES[*]} " != *" $name "* ]] && continue
    PLANNED["$name:$mode"]=1
  done
done

declare -A RESULTS

setup_example() {
  local name="$1"
  local setup="$SCRIPT_DIR/$name/setup.sh"
  if [[ -x "$setup" ]]; then
    if ! (cd "$SCRIPT_DIR/$name" && ./setup.sh >/dev/null 2>&1); then
      echo "setup.sh failed"
      return 1
    fi
  fi
  return 0
}

# How an example is invoked, as argv in EXAMPLE_ARGV: `timeout` runs a command, not a
# shell function. Most examples are the task directory itself; one whose plan the harness
# cannot hand to `ifed task` ships a run.sh instead, and the harness stays ignorant of why.
# Output is still the harness's to interpret, and exit $MODE_NOT_APPLICABLE means the example
# declines the mode.
example_argv() {
  local mode="$1" server="${2:-}"
  if [[ -x ./run.sh ]]; then
    EXAMPLE_ARGV=(./run.sh "$mode" "$server")
    return
  fi
  case "$mode" in
    test) EXAMPLE_ARGV=(ifed task play .) ;;
    simulation) EXAMPLE_ARGV=(ifed task run . --server simulation --plain) ;;
    *) EXAMPLE_ARGV=(ifed task run . --server "$server" --no-wait --plain) ;;
  esac
}

cleanup_example() {
  local name="$1"
  rm -rf "$SCRIPT_DIR/$name/runs" "$SCRIPT_DIR/$name"/*/runs
}

declare -a FAILURE_LOGS=()
declare -A MODE_FIRST
for mode in "${MODES[@]}"; do MODE_FIRST[$mode]=true; done

get_timeout() {
  local mode="$1" dir="$2"
  if [[ "${MODE_FIRST[$mode]}" == "true" ]]; then
    MODE_FIRST[$mode]=false
    echo "$WARMUP_TIMEOUT"
  elif [[ -x "$dir/run.sh" ]]; then
    # An example driving itself may bring up its own stack, so the shared-stack budget
    # does not apply to it.
    echo "$WARMUP_TIMEOUT"
  else
    echo "$NORMAL_TIMEOUT"
  fi
}

# ---------------------------------------------------------------------------
# Run a single example (test / simulation)
# ---------------------------------------------------------------------------
run_one() {
  local name="$1" mode="$2"
  local t
  t=$(get_timeout "$mode" "$SCRIPT_DIR/$name")
  local start end elapsed status
  local outfile
  outfile=$(mktemp)

  cd "$SCRIPT_DIR/$name"
  start=$(date +%s)

  local rc=0
  example_argv "$mode"
  timeout --foreground "$t" "${EXAMPLE_ARGV[@]}" >"$outfile" 2>&1 || rc=$?
  if [[ "$rc" -eq "$MODE_NOT_APPLICABLE" ]]; then
    status="SKIP"
  elif [[ "$mode" == "simulation" ]]; then
    # Success marker in plain mode is the `Result: <path>` line printed after the
    # task finishes and the result state is downloaded. Only emitted on success.
    if [[ "$rc" -eq 0 ]] && grep -q "^Result: " "$outfile" 2>/dev/null; then status="PASS"; else status="FAIL"; fi
  else
    if [[ "$rc" -eq 0 ]]; then status="PASS"; else status="FAIL"; fi
  fi

  # Keep the output of a failure: the summary alone gives nothing to diagnose from.
  if [[ "$status" == "FAIL" || "$status" == "TIMEOUT" ]]; then
    local keep="${TMPDIR:-/tmp}/ifed-example-$name-$mode.log"
    mv "$outfile" "$keep"
    FAILURE_LOGS+=("$keep")
  else
    rm -f "$outfile"
  fi
  end=$(date +%s)
  elapsed=$((end - start))
  cleanup_example "$name"
  RESULTS["$name:$mode"]="$status:$elapsed"

  case "$status" in
    PASS)    printf "  ${GREEN}PASS${NC}  %-40s %s  %3ds\n" "$name" "$mode" "$elapsed" ;;
    FAIL)    printf "  ${RED}FAIL${NC}  %-40s %s  %3ds\n" "$name" "$mode" "$elapsed" ;;
    TIMEOUT) printf "  ${YELLOW}TIME${NC}  %-40s %s  %3ds\n" "$name" "$mode" "$elapsed" ;;
    SKIP)    printf "  ${CYAN}SKIP${NC}  %-40s %s  (mode not applicable)\n" "$name" "$mode" ;;
  esac
}

remote_failed() {
  local name="$1" mode="$2" elapsed="$3" output="$4" why="$5"
  local keep="${TMPDIR:-/tmp}/ifed-example-$name-$mode.log"
  printf '%s\n' "$output" > "$keep"
  FAILURE_LOGS+=("$keep")
  RESULTS["$name:$mode"]="FAIL:$elapsed"
  printf "    ${RED}FAIL${NC}  %s  %3ds  (%s)\n" "$name" "$elapsed" "$why"
}

# ---------------------------------------------------------------------------
# Remote env: submit all with --no-wait, poll with `ifed task status`
# ---------------------------------------------------------------------------
run_remote() {
  local mode="$1" server="$2"
  declare -A TASK_IDS=()
  declare -A TASK_STARTS=()
  local remote_examples=()

  printf "  Submitting tasks...\n"
  local stuck=0
  for name in "${EXAMPLES[@]}"; do
    [[ -n "${PLANNED[$name:$mode]:-}" ]] || continue
    if [[ "$stuck" -ge "$REMOTE_MAX_STUCK_SUBMITS" ]]; then
      printf "    ${RED}%d submits in a row did not return: %s is not answering, stopping${NC}\n" \
        "$stuck" "$server"
      for rest in "${EXAMPLES[@]}"; do
        [[ -n "${PLANNED[$rest:$mode]:-}" ]] || continue
        [[ -n "${RESULTS[$rest:$mode]:-}" ]] || RESULTS["$rest:$mode"]="ERROR:0"
      done
      break
    fi
    if ! setup_output=$(setup_example "$name"); then
      RESULTS["$name:$mode"]="FAIL:0"
      printf "    ${RED}FAIL${NC}  %s  (%s)\n" "$name" "$setup_output"
      continue
    fi

    cd "$SCRIPT_DIR/$name"
    TASK_STARTS[$name]=$(date +%s)
    local output rc=0
    # `--plain` forces line-based output (Mordant otherwise stays in pretty mode
    # under shell capture, which buries the task id in the panel title).
    example_argv "$mode" "$server"
    output=$(timeout --foreground "$REMOTE_SUBMIT_TIMEOUT" "${EXAMPLE_ARGV[@]}" 2>&1) || rc=$?
    if [[ "$rc" -eq 124 ]]; then stuck=$((stuck + 1)); else stuck=0; fi
    local tid
    tid=$(echo "$output" | grep -o 'Task created: [a-f0-9-]*' | head -1 | cut -d' ' -f3)

    local elapsed=$(($(date +%s) - ${TASK_STARTS[$name]}))

    if [[ "$rc" -eq "$MODE_NOT_APPLICABLE" ]]; then
      RESULTS["$name:$mode"]="SKIP:0"
      printf "    ${CYAN}SKIP${NC}  %s  (mode not applicable)\n" "$name"
      cleanup_example "$name"
      continue
    fi

    if [[ "$rc" -eq 124 ]]; then
      remote_failed "$name" "$mode" "$elapsed" "$output" \
        "$(printf 'did not return in %ds' "$REMOTE_SUBMIT_TIMEOUT")"
      cleanup_example "$name"
      continue
    fi

    if [[ "$rc" -ne 0 ]]; then
      remote_failed "$name" "$mode" "$elapsed" "$output" "$(printf 'exit %d' "$rc")"
      cleanup_example "$name"
      continue
    fi

    # An example that ran its iterations here grades on its own exit: a client-closed
    # session stays at its last iteration, so `task status` never reports COMPLETED.
    if grep -q "^Result: " <<<"$output"; then
      RESULTS["$name:$mode"]="PASS:$elapsed"
      printf "  ${GREEN}PASS${NC}  %-40s %s  %3ds  (self-graded)\n" "$name" "$mode" "$elapsed"
      cleanup_example "$name"
      continue
    fi

    if [[ -n "$tid" ]]; then
      TASK_IDS[$name]="$tid"
      remote_examples+=("$name")
      printf "    %-40s %s\n" "$name" "$tid"
    else
      remote_failed "$name" "$mode" "$elapsed" "$output" "no task id"
    fi
    cleanup_example "$name"
  done

  if [[ ${#remote_examples[@]} -eq 0 ]]; then return; fi

  local remote_timeout=$((REMOTE_PER_TASK_TIMEOUT * ${#remote_examples[@]}))
  printf "\n  Polling %d tasks (timeout %ds)...\n" "${#remote_examples[@]}" "$remote_timeout"
  local poll_deadline=$(($(date +%s) + remote_timeout))
  declare -A FINISHED=()
  local finished_count=0

  declare -A REPORTED_ERR_COUNT=()
  while [[ $finished_count -lt ${#remote_examples[@]} && $(date +%s) -lt $poll_deadline ]]; do
    sleep "$REMOTE_POLL_INTERVAL"
    for name in "${remote_examples[@]}"; do
      [[ -n "${FINISHED[$name]:-}" ]] && continue
      local tid="${TASK_IDS[$name]}"
      local status_out
      status_out=$(timeout 10 ifed task status "$tid" --server "$server" 2>&1 || true)
      local elapsed=$(($(date +%s) - ${TASK_STARTS[$name]}))

      if echo "$status_out" | grep -q "^COMPLETED$"; then
        FINISHED[$name]=1
        finished_count=$((finished_count + 1))
        RESULTS["$name:$mode"]="PASS:$elapsed"
        printf "  ${GREEN}PASS${NC}  %-40s %s  %3ds\n" "$name" "$mode" "$elapsed"
      elif echo "$status_out" | grep -q "^FAILED"; then
        FINISHED[$name]=1
        finished_count=$((finished_count + 1))
        RESULTS["$name:$mode"]="FAIL:$elapsed"
        local fail_msg
        fail_msg=$(echo "$status_out" | grep "^FAILED" | head -1)
        printf "  ${RED}ERROR${NC} %-40s %s  %3ds  (%s)\n" "$name" "$mode" "$elapsed" "$fail_msg"
      else
        # No terminal status. Detect agent aborts mid-flight: the task workflow
        # may keep waiting for cardinality even when every assigned agent has
        # aborted, so we have to surface the error count ourselves rather than
        # rely on the workflow to mark FAILED in time.
        local err_line err_total
        err_line=$(echo "$status_out" | grep "^errors:" | head -1)
        err_total=$(echo "$err_line" | sed -nE 's/.*total=([0-9]+).*/\1/p')
        if [[ -n "$err_total" && "$err_total" -gt 0 ]]; then
          local prev="${REPORTED_ERR_COUNT[$name]:-0}"
          if [[ "$err_total" != "$prev" ]]; then
            REPORTED_ERR_COUNT[$name]="$err_total"
            printf "  ${RED}ERROR${NC} %-40s %s  %3ds  (agent aborts: %s)\n" \
              "$name" "$mode" "$elapsed" "$err_line"
          fi
          # Iteration cardinality is 2 in every example. Once at least 2*iters of
          # aborts have piled up with no progress, we treat the task as failed —
          # the workflow is wedged and waiting won't help.
          if [[ "$err_total" -ge 4 ]]; then
            FINISHED[$name]=1
            finished_count=$((finished_count + 1))
            RESULTS["$name:$mode"]="FAIL:$elapsed"
            printf "  ${RED}FAIL${NC}  %-40s %s  %3ds  (giving up: %s aborts and no progress)\n" \
              "$name" "$mode" "$elapsed" "$err_total"
          fi
        fi
      fi
    done
  done

  for name in "${remote_examples[@]}"; do
    if [[ -z "${FINISHED[$name]:-}" ]]; then
      local elapsed=$(($(date +%s) - ${TASK_STARTS[$name]}))
      RESULTS["$name:$mode"]="TIMEOUT:$elapsed"
      printf "  ${YELLOW}TIME${NC}  %-40s %s  %3ds\n" "$name" "$mode" "$elapsed"
    fi
  done
}

# ---------------------------------------------------------------------------
# Docker compose lifecycle
# ---------------------------------------------------------------------------
DOCKER_UP=false
# agent-hive, driver, assigner, executor, artifact-storage, temporal-server
HEALTHY_MIN=6
: "${DOCKER_BUILD_TIMEOUT:=2700}"

# A cold buildkit cache rebuilds 13 images (Gradle runs inside each), so report progress rather
# than going silent for a quarter of an hour. Returns 2 when the build ran out of time.
compose_build() {
  local build_args=(--build)
  [[ "${IFED_COMPOSE_PREBUILT:-false}" == "true" ]] && build_args=(--no-build --pull never)
  docker compose --progress plain up "${build_args[@]}" -d >/tmp/ifed_compose_up.log 2>&1 &
  local build_pid=$! build_start=$SECONDS step="" last="" done_layers=0 el=0 last_print=-60 last_resources=-60
  while kill -0 "$build_pid" 2>/dev/null; do
    el=$((SECONDS - build_start))
    if [[ "${CI:-}" == "true" && -r /proc/meminfo && $((el - last_resources)) -ge 60 ]]; then
      awk '/^MemAvailable:/ {printf "    Host memory available: %.1f GiB\n", $2 / 1048576}' /proc/meminfo
      df -Pk "$REPO_ROOT" | awk 'NR == 2 {printf "    Host disk available: %.1f GiB\n", $4 / 1048576}'
      last_resources=$el
    fi
    if [[ "$el" -gt "$DOCKER_BUILD_TIMEOUT" ]]; then
      kill "$build_pid" 2>/dev/null
      printf "  ${RED}image build exceeded ${DOCKER_BUILD_TIMEOUT}s${NC}\n"
      return 2
    fi
    step=$(grep -oE '^#[0-9]+ \[[^]]+\]' /tmp/ifed_compose_up.log 2>/dev/null \
      | tail -1 | sed -E 's/^#[0-9]+ \[//; s/\]$//')
    # A long step emits no new header, so keep a heartbeat going or it reads as a hang again.
    if [[ -n "$step" ]] && [[ "$step" != "$last" || $((el - last_print)) -ge 60 ]]; then
      done_layers=$(grep -cE '^#[0-9]+ (DONE|CACHED)' /tmp/ifed_compose_up.log 2>/dev/null || true)
      printf "    [%02d:%02d] %s layers done · %s\n" $((el / 60)) $((el % 60)) "$done_layers" "$step"
      last="$step"; last_print=$el
    fi
    sleep 5
  done
  wait "$build_pid"
}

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
  if [[ "${IFED_COMPOSE_PREBUILT:-false}" == "true" ]]; then
    printf "  Starting prebuilt images\n"
  else
    printf "  Building images (cold cache: ~15 min, warm: ~1 min)\n"
  fi
  local attempt rc
  for attempt in 1 2; do
    compose_build && break
    rc=$?
    # A timeout is the build being slow, not flaky; a second 45-minute wait proves nothing.
    if [[ "$rc" -eq 2 || "$attempt" -eq 2 ]]; then
      printf "  ${RED}docker compose startup failed:${NC}\n"
      tail -20 /tmp/ifed_compose_up.log | sed 's/^/    /'
      return 1
    fi
    # Buildkit keeps the layers it finished, so the retry resumes at the step that failed.
    printf "  ${YELLOW}build attempt %d failed, retrying:${NC}\n" "$attempt"
    tail -5 /tmp/ifed_compose_up.log | sed 's/^/    /'
    sleep 10
  done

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
printf "Modes: %s\n" "${MODES[*]}"
printf "Timeouts: warmup=%ds, normal=%ds, remote=%ds/task\n\n" \
  "$WARMUP_TIMEOUT" "$NORMAL_TIMEOUT" "$REMOTE_PER_TASK_TIMEOUT"

for mode in "${MODES[@]}"; do
  planned=0
  for name in "${EXAMPLES[@]}"; do [[ -n "${PLANNED[$name:$mode]:-}" ]] && planned=$((planned + 1)); done
  printf "${BOLD}── %s (%d examples) ──${NC}\n" "$mode" "$planned"
  if [[ "$mode" == "docker" ]]; then
    previous_failed=false
    for result in "${RESULTS[@]}"; do
      case "$result" in FAIL:*|TIMEOUT:*|ERROR:*) previous_failed=true ;; esac
    done
    if [[ "$previous_failed" == true ]]; then
      echo "  Skipping Docker because an earlier mode failed."
      for name in "${EXAMPLES[@]}"; do
        [[ -n "${PLANNED[$name:docker]:-}" ]] && RESULTS["$name:docker"]="SKIP:0"
      done
      continue
    fi
  fi
  if ! activate_mode "$mode"; then
    echo "  Mode preparation failed: $mode"
    for name in "${EXAMPLES[@]}"; do
      [[ -n "${PLANNED[$name:$mode]:-}" ]] && RESULTS["$name:$mode"]="ERROR:0"
    done
    continue
  fi
  if [[ "$mode" == "docker" ]]; then
    if [[ "$DOCKER_UP" != "true" ]] && ! docker_start; then
      # Stack didn't come up: record docker as an ERROR for every example so it
      # surfaces in the summary and fails the suite, rather than a silent skip.
      for name in "${EXAMPLES[@]}"; do
        [[ -n "${PLANNED[$name:docker]:-}" ]] && RESULTS["$name:docker"]="ERROR:0"
      done
      echo ""
      continue
    fi
    run_remote docker "$DOCKER_SERVER"
    # Don't let docker_start's local-storage override leak into later modes (e.g. stgn).
    unset IFED_STORAGE_TYPE IFED_STORAGE_HTTP_ENDPOINT
  elif [[ "$mode" == "stgn" ]]; then
    run_remote stgn "$IFED_STGN_SERVER"
  elif [[ "$mode" == "prod" ]]; then
    run_remote prod "$IFED_PROD_SERVER"
  else
    for name in "${EXAMPLES[@]}"; do
      [[ -n "${PLANNED[$name:$mode]:-}" ]] || continue
      if ! setup_output=$(setup_example "$name"); then
        RESULTS["$name:$mode"]="FAIL:0"
        printf "  ${RED}FAIL${NC}  %-40s %s  (%s)\n" "$name" "$mode" "$setup_output"
        continue
      fi
      run_one "$name" "$mode"
    done
  fi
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

if (( ${#FAILURE_LOGS[@]} > 0 )); then
  printf "\n${BOLD}Failure output${NC}\n"
  for logf in "${FAILURE_LOGS[@]}"; do
    printf "\n${RED}--- %s ---${NC}\n" "$(basename "$logf")"
    tail -20 "$logf"
  done
  printf "\n"
fi

pass=0 fail=0 timed=0 skip=0 errored=0
for name in "${EXAMPLES[@]}"; do
  row=false
  for mode in "${MODES[@]}"; do [[ -n "${PLANNED[$name:$mode]:-}" ]] && row=true; done
  [[ "$row" == "true" ]] || continue
  printf "%-40s" "$name"
  for mode in "${MODES[@]}"; do
    if [[ -z "${PLANNED[$name:$mode]:-}" ]]; then printf "  %-6s        " "-"; continue; fi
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
