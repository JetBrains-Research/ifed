#!/bin/bash
set -e

source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/../../../script/common/upgrade.sh"
export IFED_ENV=prod
prod_preflight
RELEASE_NAME=oauth-bearer
POD_SELECTOR="app=oauth-bearer"
generate_image_tag "$1"
ensure_image "auth/bearer/Dockerfile"
trap 'show_debug_info' ERR
helm_deploy
show_success
