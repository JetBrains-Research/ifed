#!/usr/bin/env bash
# The script drives the iterations itself, so there is no plan directory and no iteration count.
# `test` steps in this process over a LocalDatastore, `simulation` brings up a local stack, and
# the remote modes open a client-driven task on a cluster.
set -uo pipefail
cd "$(dirname "$0")"
source ../local-stack.sh
source ../local-wheels.sh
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

prepare_env "$mode"

case "$mode" in
  test)       # LocalDatastore over Reviews.from_rows: no server, no agents, and no data file.
              server=local ;;
  simulation) # the agents read datastore.yaml, which holds the same rows inline
              start_local_stack "$WORK" 2 || fail "the local stack did not come up" ;;
  remote|"")  [[ -n "$server" ]] || fail "usage: ./run.sh <server>   # stgn, prod, or a base URL" ;;
  *)          server="$mode" ;;  # invoked by hand: ./run.sh stgn
esac

# --no-sync because prepare_env owns the environment, and re-resolving here would lose its
# local wheels. A failed task raises, so a clean exit means the run finished.
uv run --no-sync python reviews.py "$server" || fail "reviews.py did not run to completion"

echo "Result: reviews.py ran against $server"
