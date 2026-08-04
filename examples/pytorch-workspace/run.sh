#!/usr/bin/env bash
# Run this example in one environment: play | simulation | docker | stgn | prod
set -euo pipefail
cd "$(dirname "$0")"

case "${1-}" in
  play|simulation|docker|stgn|prod) ;;
  *) echo "usage: $(basename "$0") play|simulation|docker|stgn|prod" >&2; exit 64 ;;
esac

case "$1" in
  play)
    # Exit 20 = cannot run here, as distinct from failing here. Raised before
    # `make` because make normalises any recipe failure to exit 2.
    echo "pytorch-workspace has no play runner: neither plan.py defines __main__" >&2
    exit 20 ;;
esac

if [[ -x ./setup.sh ]]; then ./setup.sh; fi

IFED=$([ -x "$HOME/.local/ifed/ifed" ] && echo "$HOME/.local/ifed/ifed" || echo ifed)

case "$1" in
  play)       exec make play ;;
  simulation) exec make simulate ;;
  stgn)       exec make stgn ;;
  prod)       exec make prod ;;
  # The docker-compose stack is a harness concern, so it has no Makefile target.
  docker)     for t in task-a task-b; do
                "$IFED" task run "$t" --workspace . --server "${DOCKER_SERVER:-http://localhost:15080}" || exit 1
              done ;;
esac
