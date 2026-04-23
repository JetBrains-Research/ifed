#!/bin/bash
set -e

source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/../../script/common/upgrade.sh"
export IFED_ENV=stgn
ensure_kube_context
export RELEASE_NAME=driver
export POD_SELECTOR="app=driver"
generate_image_tag "$1"
ensure_image "driver/server/Dockerfile"
trap 'show_debug_info' ERR
helm_deploy
show_success
