#!/bin/bash
set -e

source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/../../script/common/upgrade.sh"
RELEASE_NAME=driver
POD_SELECTOR="app=driver"
generate_image_tag "$1"
ensure_image "driver/server/Dockerfile"
trap 'show_debug_info' ERR
helm_deploy
show_success
