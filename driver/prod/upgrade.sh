#!/bin/bash
set -e

source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/../../script/common/upgrade.sh"
export IFED_ENV=prod
ensure_kube_context
prod_preflight
export RELEASE_NAME=driver
export POD_SELECTOR="app=driver"
resolve_promotion_tag "$1"
require_image
trap 'show_debug_info' ERR
helm_deploy
show_success
