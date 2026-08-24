#!/usr/bin/env bash
# The script drives the iterations itself, so there is no plan directory and no iteration count.
# `test` steps in this process over a LocalDatastore, `simulation` brings up a local stack, and
# the remote modes open a client-driven task on a cluster.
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

# --no-sync because setup.sh owns the environment, and re-resolving here would lose its
# local wheels. A failed task raises, so a clean exit means the run finished.
uv run --no-sync python session.py "$server" || fail "session.py did not run to completion"

echo "Result: session.py ran against $server"
