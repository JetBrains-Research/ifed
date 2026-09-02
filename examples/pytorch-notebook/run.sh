#!/usr/bin/env bash
# The notebook is the task: there is no plan directory for `ifed task` to run. `test` trains in this
# process over a LocalDatastore, `simulation` brings up a local stack, and the remote modes
# submit to a cluster.
set -uo pipefail
cd "$(dirname "$0")"
source ../local-stack.sh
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

case "$mode" in
  test)       # LocalDatastore: no server, no agents, this process trains on iris.parquet.
              [[ -f iris.parquet ]] || fail "no iris.parquet: run ./setup.sh first"
              server=local ;;
  simulation) [[ -f iris.parquet ]] || fail "no iris.parquet: run ./setup.sh first"
              start_local_stack "$WORK" 2 || fail "the local stack did not come up" ;;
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
