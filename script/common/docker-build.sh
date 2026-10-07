#!/usr/bin/env bash
set -euo pipefail
scope=$1
shift
cache=()
if [[ "${IFED_DOCKER_CACHE:-0}" == 1 ]]; then
  cache=(--cache-from "type=gha,scope=cd-$scope" --cache-to "type=gha,scope=cd-$scope,mode=max")
fi
exec docker buildx build "${cache[@]}" "$@"
