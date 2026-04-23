#!/bin/bash
set -e

source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/../../script/common/upgrade.sh"
export IFED_ENV=stgn
ensure_kube_context
RELEASE_NAME=assigner
POD_SELECTOR="app=assigner"
generate_image_tag "$1"
ensure_image "assigner/server/Dockerfile"
trap 'show_debug_info' ERR
helm_deploy
show_success
