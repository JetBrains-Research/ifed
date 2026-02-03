#!/bin/bash
set -e

echo "=== Setting up External Secrets Operator ==="

if ! helm repo list | grep -q external-secrets; then
  echo "Adding external-secrets helm repo..."
  helm repo add external-secrets https://charts.external-secrets.io
fi

helm repo update

echo "Installing/upgrading External Secrets Operator..."
helm upgrade --install external-secrets external-secrets/external-secrets \
  --namespace external-secrets \
  --create-namespace \
  --wait

echo "Creating ClusterSecretStore for GCP..."
kubectl apply -f "$(dirname "$0")/cluster-secret-store.yaml"

echo "=== Setup complete ==="
echo ""
echo "External Secrets Operator is installed."
echo "ClusterSecretStore 'gcp-secret-store' is configured for project: jetbrains-fed-compute"
