#!/bin/bash
set -e

source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/../../script/common/upgrade.sh"
export IFED_ENV=prod
ensure_kube_context
prod_preflight
export NAMESPACE=monitoring

echo "=== Monitoring Production Uninstall ==="
helm uninstall monitoring -n monitoring 2>/dev/null \
  && echo "monitoring uninstalled." \
  || echo "monitoring not found, skipping."

# The Prometheus PVC (premium-rwo, DELETE reclaim by default) and the kube-prometheus-stack CRDs are left in place.
echo "Note: PVC and CRDs are left in place; delete manually for a full teardown."
