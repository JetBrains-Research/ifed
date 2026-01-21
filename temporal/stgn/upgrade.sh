#!/bin/bash
set -e

NAMESPACE=default
RELEASE_NAME=temporal
PROJECT=jetbrains-fed-compute
SECRET_NAME=jetbrains-fed-compute-stgn-temporal-postgres-password
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

echo "=== Temporal Staging Deployment ==="

# Add Temporal Helm repo if not already added
if ! helm repo list | grep -q "temporal"; then
  echo "Adding Temporal Helm repository..."
  helm repo add temporal https://go.temporal.io/helm-charts
fi

echo "Updating Helm repositories..."
helm repo update temporal

# Sync postgres password from GCP Secret Manager to Kubernetes
echo ""
echo "Syncing postgres password from GCP Secret Manager..."
if gcloud secrets versions access latest --secret="$SECRET_NAME" --project="$PROJECT" > /dev/null 2>&1; then
  PASSWORD=$(gcloud secrets versions access latest --secret="$SECRET_NAME" --project="$PROJECT")
  kubectl create secret generic temporal-postgres-password \
    --from-literal=password="$PASSWORD" \
    --namespace="$NAMESPACE" \
    --dry-run=client -o yaml | kubectl apply -f -
  echo "Password secret synced successfully."
else
  echo "Warning: Could not fetch password from GCP Secret Manager."
  echo "Make sure the database exists and you have access to the secret."
  exit 1
fi

# Deploy Temporal (schema setup is handled by the Temporal chart)
echo ""
echo "Deploying Temporal..."

show_debug_info() {
  echo ""
  echo "=== Deployment failed. Showing debug information ==="
  echo ""
  echo "Pod status:"
  kubectl get pods -n $NAMESPACE -l app.kubernetes.io/instance=temporal
  echo ""
  echo "Recent events:"
  kubectl get events -n $NAMESPACE --sort-by='.lastTimestamp' | tail -20
  echo ""
  echo "Schema job logs (if available):"
  kubectl logs -n $NAMESPACE -l app.kubernetes.io/component=schema --tail=50 2>/dev/null || echo "No schema job logs"
}

trap 'show_debug_info' ERR

helm upgrade --install $RELEASE_NAME temporal/temporal \
  --namespace $NAMESPACE \
  --values "$SCRIPT_DIR/values.yaml" \
  --wait \
  --timeout 10m

echo ""
echo "=== Deployment successful! ==="
echo ""
echo "Pod status:"
kubectl get pods -n $NAMESPACE -l app.kubernetes.io/instance=temporal
echo ""
echo "Services:"
kubectl get svc -n $NAMESPACE -l app.kubernetes.io/instance=temporal
