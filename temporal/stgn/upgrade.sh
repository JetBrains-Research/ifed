#!/bin/bash
set -e

source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/../../script/common/upgrade-common.sh"

RELEASE_NAME=temporal
PROJECT=jetbrains-fed-compute
SECRET_NAME=jetbrains-fed-compute-stgn-temporal-postgres-password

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

POD_SELECTOR="app.kubernetes.io/instance=temporal"
LOG_SELECTOR="app.kubernetes.io/component=schema"

trap 'show_debug_info' ERR

# Phase 1: Deploy schema only (servers disabled to avoid CrashLoopBackOff)
echo ""
echo "Phase 1: Setting up database schema..."
helm upgrade --install $RELEASE_NAME temporal/temporal \
  --namespace $NAMESPACE \
  --values "$SCRIPT_DIR/values.yaml" \
  --set server.enabled=false \
  --set web.enabled=false \
  --timeout 10m

# Wait for schema jobs to be created and complete
echo "Waiting for schema jobs..."

# Wait for at least one schema job to exist (max 60 seconds)
echo "  Waiting for schema job to be created..."
for i in {1..30}; do
  if kubectl get jobs -n $NAMESPACE -o name 2>/dev/null | grep -q "temporal-schema"; then
    break
  fi
  sleep 2
done

# Wait for all schema jobs to complete
for job in $(kubectl get jobs -n $NAMESPACE -o name 2>/dev/null | grep "temporal-schema"); do
  echo "  Waiting for $job to complete..."
  kubectl wait --for=condition=complete "$job" -n $NAMESPACE --timeout=10m
done

echo "Schema setup complete."

# Phase 2: Deploy all components (schema already done)
echo ""
echo "Phase 2: Deploying Temporal services..."
helm upgrade --install $RELEASE_NAME temporal/temporal \
  --namespace $NAMESPACE \
  --values "$SCRIPT_DIR/values.yaml" \
  --set schema.setup.enabled=false \
  --set schema.update.enabled=false \
  --wait \
  --timeout 10m

# Phase 3: Register default namespace
echo ""
echo "Phase 3: Registering Temporal namespaces..."
kubectl exec deploy/temporal-admintools -n $NAMESPACE -- \
  tctl namespace register default \
  2>/dev/null && echo "Namespace 'default' registered." || echo "Namespace 'default' already exists."

echo ""
echo "Phase 4: Registering search attributes..."
kubectl exec deploy/temporal-admintools -n $NAMESPACE -- \
  temporal operator search-attribute create --namespace default --name Population --type Keyword \
  --address temporal-frontend:7233 \
  2>/dev/null && echo "Search attribute 'Population' created." || echo "Search attribute 'Population' already exists."
kubectl exec deploy/temporal-admintools -n $NAMESPACE -- \
  temporal operator search-attribute create --namespace default --name Assignable --type Bool \
  --address temporal-frontend:7233 \
  2>/dev/null && echo "Search attribute 'Assignable' created." || echo "Search attribute 'Assignable' already exists."

echo ""
echo "=== Deployment successful! ==="
echo ""
echo "Pod status:"
kubectl get pods -n $NAMESPACE -l app.kubernetes.io/instance=temporal
echo ""
echo "Services:"
kubectl get svc -n $NAMESPACE -l app.kubernetes.io/instance=temporal
