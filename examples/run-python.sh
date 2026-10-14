#!/usr/bin/env bash
set -euo pipefail
entry="$1"
mode="${2:-test}"
shift
if [[ $# -gt 0 ]]; then shift; fi
server=""
if [[ $# -gt 0 && "$1" != --* ]]; then
  server="$1"
  shift
fi
helper_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
source "$helper_dir/local-stack.sh"
source "$helper_dir/local-wheels.sh"
WORK=$(mktemp -d)
PIDS=()
cleanup() {
  local status=$?
  for pid in ${PIDS[@]+"${PIDS[@]}"}; do kill "$pid" 2>/dev/null || true; done
  for pid in ${PIDS[@]+"${PIDS[@]}"}; do wait "$pid" 2>/dev/null || true; done
  if [[ "$status" -ne 0 ]]; then
    for log in "$WORK"/*.log; do
      [[ -f "$log" ]] && tail -n 20 "$log" >&2
    done
  fi
  rm -rf "$WORK"
}
trap cleanup EXIT
trap 'exit 130' INT TERM
prepare_env "$mode"
case "$mode" in
  test) server=local ;;
  simulation)
    export IFED_POPULATION="/examples/$(basename "$PWD")"
    start_local_stack "$WORK" 2 "${EXAMPLE_DATASTORE:-datastore.yaml}"
    ;;
  docker)
    : "${server:?Docker server URL required}"
    ;;
  stgn|prod|remote) : "${server:?Remote server URL required}" ;;
  *) server="$mode" ;;
esac
if [[ "$server" == local ]]; then
  unset IFED_SERVER
else
  export IFED_SERVER="$server"
fi
case "$entry" in
  *.ipynb) uv run --no-sync jupyter nbconvert --to markdown --execute --stdout \
    "$entry" --ExecutePreprocessor.timeout=180 & ;;
  *) uv run --no-sync python "$entry" --server "$server" "$@" & ;;
esac
task_pid=$!
PIDS+=("$task_pid")
wait "$task_pid"
echo "Result: $entry ran against $server"
