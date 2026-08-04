#!/usr/bin/env bash
# Run this example in one environment: play | simulation | docker | stgn | prod
# Any http(s) URL also works as a target, e.g. ./run.sh https://ifed.internal
set -euo pipefail
cd "$(dirname "$0")"

case "${1-}" in
  play|simulation|docker|stgn|prod) ;;
  # Not a whitelist: any server URL is a valid target. Unknown bare words are
  # still rejected, so a typo'd environment cannot silently become a hostname.
  http://*|https://*) ;;
  *) echo "usage: $(basename "$0") play|simulation|docker|stgn|prod|<url>" >&2; exit 64 ;;
esac

# `simulation` is a mode that spawns a local stack, not an endpoint a client can
# be pointed at (ServerAliases.kt:43), so this example has no simulation form.
if [[ "$1" == "simulation" ]]; then
  echo "pytorch-functional has no simulation mode: simulation is not a server endpoint" >&2
  exit 20
fi

# Set to false when the functional API lands; the dispatch below is already real.
# main.py raises the same 20 by itself, but only after `uv sync` has downloaded
# torch — which is a lot of work to discover something we already know.
PREVIEW=true
if [[ "$PREVIEW" == "true" ]]; then
  echo "pytorch-functional is a design preview; the functional SDK is not implemented" >&2
  exit 20
fi

case "$1" in
  play) exec make play ;;
  stgn) exec make stgn ;;
  prod) exec make prod ;;
  # docker and any explicit URL go straight to the client program: the Makefile
  # only carries the fixed targets.
  *)    exec uv run python main.py "$1" ;;
esac
