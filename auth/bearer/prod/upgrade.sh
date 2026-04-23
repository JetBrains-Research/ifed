#!/bin/bash
set -e

source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/../../../script/common/upgrade.sh"
export IFED_ENV=prod
ensure_kube_context
prod_preflight
RELEASE_NAME=oauth-bearer
POD_SELECTOR="app=oauth-bearer"
resolve_promotion_tag "$1"
require_image
trap 'show_debug_info' ERR
helm_deploy
show_success
