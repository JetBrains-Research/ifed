#!/usr/bin/env bash
# This example's task is a workspace member, so the task directory is not the example
# directory. Only the ifed invocation differs; stdout is the harness's to interpret.
set -uo pipefail
cd "$(dirname "$0")"
mode="$1"
server="${2:-}"
case "$mode" in
  test)       exec ifed task play task-a --workspace . ;;
  simulation) exec ifed task run task-a --workspace . --server simulation --plain ;;
  *)          exec ifed task run task-a --workspace . --server "$server" --no-wait --plain ;;
esac
