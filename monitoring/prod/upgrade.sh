#!/bin/bash
set -e

source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/../../script/common/upgrade.sh"
export IFED_ENV=prod
ensure_kube_context
prod_preflight
export NAMESPACE=monitoring   # override the 'default' from common (secret + release namespace)

echo "=== Monitoring Production Deployment ==="
helm repo add prometheus-community https://prometheus-community.github.io/helm-charts || true
helm repo update prometheus-community

# Namespace must exist before the Grafana admin secret is synced into it.
kubectl create namespace monitoring --dry-run=client -o yaml | kubectl apply -f -

GCP_SECRET_NAME=ifed-prod-grafana-admin
K8S_SECRET_NAME=grafana-admin
K8S_SECRET_MAPPINGS=("user=user" "password=password")
sync_gcp_secret_json

helm upgrade --install monitoring prometheus-community/kube-prometheus-stack \
  --version 87.10.1 \
  --namespace monitoring \
  --create-namespace \
  --values "$SCRIPT_DIR/values.yaml" \
  --wait \
  --timeout 10m

echo "Applying IFED dashboards ConfigMap..."
dashboard_args=()   # only *.json so stray files (.DS_Store, editor swap) never leak into the ConfigMap
for f in "$REPO_ROOT"/grafana/dashboards/*.json; do dashboard_args+=(--from-file="$f"); done
kubectl create configmap ifed-dashboards -n monitoring \
  "${dashboard_args[@]}" \
  --dry-run=client -o yaml \
  | kubectl label --local -f - grafana_dashboard=1 -o yaml \
  | kubectl annotate --local -f - grafana_folder=IFED -o yaml \
  | kubectl apply -f -

echo "=== Monitoring deployment complete ==="
