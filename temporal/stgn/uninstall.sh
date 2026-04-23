#!/bin/bash
set -e

source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/../../script/common/upgrade.sh"
export IFED_ENV=stgn
ensure_kube_context
RELEASE_NAME=temporal
helm_uninstall

echo "Cleaning up secrets..."
kubectl delete secret temporal-postgres-password -n "$NAMESPACE" 2>/dev/null \
  && echo "Secret deleted." \
  || echo "Secret not found, skipping."
