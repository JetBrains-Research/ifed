#!/bin/bash
set -e

source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/../../../script/common/upgrade.sh"
export IFED_ENV=prod
ensure_kube_context
prod_preflight
REPO_ROOT="$(cd "$SCRIPT_DIR/../../.." && pwd)"
RELEASE_NAME=agent-hive
POD_SELECTOR="app=agent-hive"
resolve_promotion_tag "$1"
trap 'show_debug_info' ERR
echo "Promoting pytorch native deps: gs://ifed-stgn-deps/ -> gs://ifed-prod-deps/ ..."
gsutil -m rsync -r gs://ifed-stgn-deps/ gs://ifed-prod-deps/
require_image
helm_deploy
show_success
