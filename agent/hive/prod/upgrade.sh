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
"$REPO_ROOT/script/common/promote-deps.sh"
require_image
helm_deploy
# OnDelete strategy: helm changes the spec but won't restart pods, so force an all-at-once parallel restart.
echo "Restarting $RELEASE_NAME pods to apply the new spec..."
kubectl delete pod -l "$POD_SELECTOR" -n "$NAMESPACE"
kubectl wait --for=condition=Ready pod -l "$POD_SELECTOR" -n "$NAMESPACE" --timeout=10m
show_success
