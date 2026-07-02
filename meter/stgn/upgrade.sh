#!/bin/bash
set -e

source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/../../script/common/upgrade.sh"
export IFED_ENV=stgn
ensure_kube_context
export RELEASE_NAME=meter
export POD_SELECTOR="app=meter"
generate_image_tag "$1"
ensure_image "meter/server/Dockerfile"
trap 'show_debug_info' ERR
helm_deploy
show_success
