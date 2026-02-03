#!/bin/bash
set -e

source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/../../../script/common/upgrade.sh"
RELEASE_NAME=oauth-forward
POD_SELECTOR="app=oauth-forward"
generate_image_tag "$1"
ensure_image "auth/forward/Dockerfile"
trap 'show_debug_info' ERR
helm_deploy
show_success
