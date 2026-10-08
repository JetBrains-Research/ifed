#!/bin/bash
set -e

source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/../../script/common/upgrade.sh"
export IFED_ENV=prod
ensure_kube_context
prod_preflight

RELEASE_NAME=temporal

echo "=== Temporal Production Deployment ==="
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
    --set serviceAccount.annotations."iam\.gke\.io/gcp-service-account"=ifed-prod-cert-manager@jetbrains-fed-compute.iam.gserviceaccount.com \
    --wait
else
  echo "  google-cas-issuer already installed."
fi

echo "  Installing certificate reload controller..."
helm upgrade --install reloader https://stakater.github.io/stakater-charts/reloader-2.2.18.tgz \
  --namespace "$NAMESPACE" \
  --values "$SCRIPT_DIR/../helm/reloader-values.yaml" \
  --wait \
  --timeout 5m

echo "  Applying GoogleCASClusterIssuer and Certificate resources..."
kubectl apply -f "$SCRIPT_DIR/cert-manager.yaml"

echo "  Waiting for certificates to be ready..."
kubectl wait --for=condition=Ready certificate/temporal-server-cert -n "$NAMESPACE" --timeout=5m
kubectl wait --for=condition=Ready certificate/temporal-client-cert -n "$NAMESPACE" --timeout=5m
echo "Certificate setup complete."
echo ""
GCP_SECRET_NAME=ifed-prod-temporal-postgres-password
K8S_SECRET_NAME=temporal-postgres-password
K8S_SECRET_KEY=password
sync_gcp_secret

export POD_SELECTOR="app.kubernetes.io/instance=temporal"
export LOG_SELECTOR="app.kubernetes.io/instance=temporal,app.kubernetes.io/component=database"

trap 'show_debug_info' ERR
echo ""
echo "Phase 1: Setting up database schema..."
helm upgrade --install $RELEASE_NAME temporal/temporal \
  --version 0.73.2 \
  --namespace "$NAMESPACE" \
  --values "$SCRIPT_DIR/values.yaml" \
  --wait \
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

# Creating a search attribute causes the Temporal frontend to briefly reload and
# reject the next request with "Frontend is not healthy yet". Retry with backoff
# and tolerate "already exists" so re-runs are idempotent.
temporal_retry() {
  local label="$1"; shift
  local already_ok_pattern="$1"; shift
  local attempts=8 sleep_sec=5 out status
  for ((i=1; i<=attempts; i++)); do
    out=$(kubectl exec deploy/temporal-admintools -n "$NAMESPACE" -- "$@" 2>&1)
    status=$?
    if [ $status -eq 0 ]; then
      echo "$label: OK"
      return 0
    fi
    if [ -n "$already_ok_pattern" ] && echo "$out" | grep -qiE "$already_ok_pattern"; then
      echo "$label: already applied, OK"
      return 0
    fi
    echo "$label: attempt $i/$attempts failed, retrying in ${sleep_sec}s..."
    echo "$out" | tail -3 >&2
    sleep "$sleep_sec"
  done
  echo "$label: failed after $attempts attempts" >&2
  return 1
}

echo "Phase 3: Registering search attributes..."
temporal_retry "search-attribute Population" "already.exists" \
  temporal operator search-attribute create --namespace default --name Population --type Keyword \
  || exit 1
temporal_retry "search-attribute Assignable" "already.exists" \
  temporal operator search-attribute create --namespace default --name Assignable --type Bool \
  || exit 1

echo "Phase 4: Enabling archival visibility"
temporal_retry "history archival" "" \
  temporal operator namespace update --history-archival-state enabled -n default \
  || exit 1
temporal_retry "visibility archival" "" \
  temporal operator namespace update --visibility-archival-state enabled -n default \
  || exit 1

export SHOW_SERVICES=true
show_success
