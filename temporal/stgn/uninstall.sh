#!/bin/bash
set -e

NAMESPACE=default

echo "=== Temporal Staging Uninstall ==="

echo ""
echo "Uninstalling Temporal..."
helm uninstall temporal -n "$NAMESPACE" 2>/dev/null && echo "Temporal uninstalled." || echo "Temporal not found, skipping."

echo ""
echo "Cleaning up secrets..."
kubectl delete secret temporal-postgres-password -n "$NAMESPACE" 2>/dev/null && echo "Secret deleted." || echo "Secret not found, skipping."

echo ""
echo "=== Uninstall complete ==="
