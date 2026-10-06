#!/bin/bash
set -e

source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/../../script/common/upgrade.sh"
export IFED_ENV=stgn
ensure_kube_context
RELEASE_NAME=executor
POD_SELECTOR="app=executor"
generate_image_tag "$1"
if [[ -n "${IFED_CANDIDATE_WHEELS:-}" ]]; then
  ensure_image "executor/server/Dockerfile" --build-arg IFED_WHEELS=candidate \
    --build-context "candidatewheels=$IFED_CANDIDATE_WHEELS"
else
  ensure_image "executor/server/Dockerfile"
fi
trap 'show_debug_info' ERR
helm_deploy
show_success
