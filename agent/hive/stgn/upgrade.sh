#!/bin/bash
set -e

source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/../../../script/common/upgrade.sh"
export IFED_ENV=stgn
ensure_kube_context
REPO_ROOT="$(cd "$SCRIPT_DIR/../../.." && pwd)"
RELEASE_NAME=agent-hive
POD_SELECTOR="app=agent-hive"
generate_image_tag "$1"
trap 'show_debug_info' ERR
export IFED_DEPS_GCS_BUCKET=ifed-stgn-deps
"$REPO_ROOT/engine/pytorch/agent/deploy.sh" linux-x86_64
ensure_image "agent/hive/Dockerfile"
helm_deploy
# OnDelete strategy: helm changes the spec but won't restart pods, so force an all-at-once parallel restart.
echo "Restarting $RELEASE_NAME pods to apply the new spec..."
kubectl delete pod -l "$POD_SELECTOR" -n "$NAMESPACE"
kubectl wait --for=condition=Ready pod -l "$POD_SELECTOR" -n "$NAMESPACE" --timeout=10m
show_success
