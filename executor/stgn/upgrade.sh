#!/bin/bash
set -e

source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/../../script/common/upgrade.sh"
RELEASE_NAME=executor
POD_SELECTOR="app=executor"
generate_image_tag "$1"
ensure_image "executor/server/Dockerfile"
trap 'show_debug_info' ERR
helm_deploy
show_success
