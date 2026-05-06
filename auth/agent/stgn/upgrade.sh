#!/bin/bash
set -e

source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/../../../script/common/upgrade.sh"
export IFED_ENV=stgn
ensure_kube_context
RELEASE_NAME=oauth-agent
POD_SELECTOR="app=oauth-agent"
generate_image_tag "$1"
ensure_image "auth/agent/Dockerfile"
trap 'show_debug_info' ERR
helm_deploy
show_success
