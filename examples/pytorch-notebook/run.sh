#!/usr/bin/env bash
# The notebook is the task: there is no plan directory for `ifed task` to run. `simulation` brings
# up a local `ifed server` and two agents; the remote modes submit to a cluster.
set -uo pipefail
cd "$(dirname "$0")"
mode="${1:-}"
server="${2:-}"

WORK=$(mktemp -d) || exit 1
PIDS=()
cleanup() {
  local pid
  for pid in ${PIDS+"${PIDS[@]}"}; do kill "$pid" 2>/dev/null; done
  for pid in ${PIDS+"${PIDS[@]}"}; do wait "$pid" 2>/dev/null; done
  rm -rf "$WORK"
}
trap cleanup EXIT
trap 'exit 130' INT TERM

fail() { printf 'FAIL: %s\n' "$*" >&2; exit 1; }

# Simulated agents and the compile step need the bridge from this checkout when there is one:
# a published bridge has a different hash, and FEDERATE would stall instead of failing.
BRIDGE=../../engine/pytorch/agent/build/native-libs
if [[ -z "${IFED_BRIDGE_PATH:-}" && -d "$BRIDGE" ]]; then
  export IFED_BRIDGE_PATH="$(cd "$BRIDGE" && pwd)"
fi

start_simulation() {
  ifed server --port 0 --work-dir "$WORK/server" >"$WORK/server.log" 2>&1 &
  local server_pid=$!
  PIDS+=("$server_pid")
  local _
  for _ in $(seq 1 240); do
    server=$(sed -nE 's#^Server running at (http://[^ ]+)$#\1#p' "$WORK/server.log" | head -1)
    [[ -n "$server" ]] && break
    kill -0 "$server_pid" 2>/dev/null || { cat "$WORK/server.log" >&2; fail "ifed server exited"; }
    sleep 0.5
  done
  [[ -n "$server" ]] || { cat "$WORK/server.log" >&2; fail "ifed server published no port in 120s"; }
  # cardinality=2 in the notebook, and `ifed agent` is one agent, so start two.
  local i
  for i in 1 2; do
    ifed agent datastore.yaml --server "$server" --population /hive >"$WORK/agent-$i.log" 2>&1 &
    PIDS+=($!)
  done
}

# 63 tells examples/test.sh the mode does not apply here, so it skips instead of failing.
case "$mode" in
  test)       echo "no plan directory: 'test' does not apply to a notebook"; exit 63 ;;
  simulation) [[ -f iris.parquet ]] || fail "no iris.parquet: run ./setup.sh first"
              start_simulation ;;
  remote|"")  [[ -n "$server" ]] || fail "usage: ./run.sh <server>   # stgn, prod, or a base URL" ;;
  *)          server="$mode" ;;  # invoked by hand: ./run.sh stgn
esac

[[ -d .venv ]] || fail "no .venv: run ./setup.sh first"

# The notebook reads IFED_SERVER, so it runs unmodified. Markdown on stdout carries the cell
# output (the task id with it); a cell that raises makes nbconvert exit non-zero. --no-sync
# because setup.sh owns the environment, and re-resolving here would lose its local wheels.
IFED_SERVER="$server" uv run --no-sync jupyter nbconvert --to markdown --execute --stdout \
  iris.ipynb --ExecutePreprocessor.timeout=1800 || fail "the notebook did not run to completion"

echo "Result: iris.ipynb ran against $server"
