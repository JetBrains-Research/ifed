#!/bin/bash
set -e

source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/../../script/common/upgrade.sh"
export IFED_ENV=prod
ensure_kube_context
prod_preflight
RELEASE_NAME=api-gate
POD_SELECTOR="app=api-gate"
resolve_promotion_tag "$1"
require_image
trap 'show_debug_info' ERR
helm_deploy
show_success
