#!/bin/bash
set -e

source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/../../script/common/upgrade.sh"

RELEASE_NAME=temporal

echo "=== Temporal Staging Deployment ==="
if ! helm repo list | grep -q "jetstack"; then
  echo "Adding Jetstack Helm repository..."
  helm repo add jetstack https://charts.jetstack.io
fi

if ! helm repo list | grep -q "temporal"; then
  echo "Adding Temporal Helm repository..."
  helm repo add temporal https://go.temporal.io/helm-charts
fi

echo "Updating Helm repositories..."
helm repo update jetstack temporal

echo ""
echo "Phase 0: Installing cert-manager and Google CAS Issuer..."
if ! helm status cert-manager -n cert-manager >/dev/null 2>&1; then
  echo "  Installing cert-manager..."
  kubectl create namespace cert-manager --dry-run=client -o yaml | kubectl apply -f -
  helm upgrade --install cert-manager jetstack/cert-manager \
    --namespace cert-manager \
    --version v1.19.2 \
    --set crds.enabled=true \
    --wait
else
  echo "  cert-manager already installed."
fi

if ! helm status google-cas-issuer -n cert-manager >/dev/null 2>&1; then
  echo "  Installing google-cas-issuer..."
  helm upgrade --install google-cas-issuer jetstack/cert-manager-google-cas-issuer \
    --namespace cert-manager \
    --version v0.10.2 \
    --set serviceAccount.annotations."iam\.gke\.io/gcp-service-account"=ifed-stgn-cert-manager@jetbrains-fed-compute.iam.gserviceaccount.com \
    --wait
else
  echo "  google-cas-issuer already installed."
fi

echo "  Applying GoogleCASClusterIssuer and Certificate resources..."
kubectl apply -f "$SCRIPT_DIR/cert-manager.yaml"

echo "  Waiting for certificates to be ready..."
kubectl wait --for=condition=Ready certificate/temporal-server-cert -n temporal --timeout=5m 2>/dev/null || echo "  Server certificate pending (namespace may not exist yet)."
kubectl wait --for=condition=Ready certificate/temporal-client-cert -n default --timeout=5m 2>/dev/null || echo "  Client certificate pending."
echo "Certificate setup complete."
echo ""
GCP_SECRET_NAME=jetbrains-fed-compute-stgn-temporal-postgres-password
K8S_SECRET_NAME=temporal-postgres-password
K8S_SECRET_KEY=password
sync_gcp_secret

export POD_SELECTOR="app.kubernetes.io/instance=temporal"
export LOG_SELECTOR="app.kubernetes.io/component=schema"

trap 'show_debug_info' ERR
echo ""
echo "Phase 1: Setting up database schema..."
helm upgrade --install $RELEASE_NAME temporal/temporal \
  --namespace "$NAMESPACE" \
  --values "$SCRIPT_DIR/values.yaml" \
  --set server.enabled=false \
  --set web.enabled=false \
  --timeout 10m

echo "Waiting for schema jobs..."
echo "  Waiting for schema job to be created..."
for _ in {1..30}; do
  if kubectl get jobs -n "$NAMESPACE" -o name 2>/dev/null | grep -q "temporal-schema"; then
    break
  fi
  sleep 2
done

for job in $(kubectl get jobs -n "$NAMESPACE" -o name 2>/dev/null | grep "temporal-schema"); do
  echo "  Waiting for $job to complete..."
  kubectl wait --for=condition=complete "$job" -n "$NAMESPACE" --timeout=10m
done

echo "Schema setup complete."

echo ""
echo "Phase 2: Deploying Temporal services..."
helm upgrade --install $RELEASE_NAME temporal/temporal \
  --namespace "$NAMESPACE" \
  --values "$SCRIPT_DIR/values.yaml" \
  --set schema.setup.enabled=false \
  --set schema.update.enabled=false \
  --wait \
  --timeout 10m

echo ""
echo "Phase 3: Registering Temporal namespaces..."
kubectl exec deploy/temporal-admintools -n "$NAMESPACE" -- \
  tctl namespace register default \
  2>/dev/null && echo "Namespace 'default' registered." || echo "Namespace 'default' already exists."

echo ""
echo "Phase 4: Registering search attributes..."
kubectl exec deploy/temporal-admintools -n "$NAMESPACE" -- \
  temporal operator search-attribute create --namespace default --name Population --type Keyword \
  2>/dev/null && echo "Search attribute 'Population' created." || echo "Search attribute 'Population' already exists."
kubectl exec deploy/temporal-admintools -n "$NAMESPACE" -- \
  temporal operator search-attribute create --namespace default --name Assignable --type Bool \
  2>/dev/null && echo "Search attribute 'Assignable' created." || echo "Search attribute 'Assignable' already exists."

echo "Phase 5: Enabling archival visibility"
kubectl exec deploy/temporal-admintools -n "$NAMESPACE" -- \
  temporal operator namespace update --history-archival-state enabled -n default \
  2>/dev/null && echo "History archival enabled." || echo "History archival already enabled."
kubectl exec deploy/temporal-admintools -n "$NAMESPACE" -- \
  temporal operator namespace update --visibility-archival-state enabled -n default \
  2>/dev/null && echo "Visibility archival enabled." || echo "Visibility archival already enabled."

export SHOW_SERVICES=true
show_success
