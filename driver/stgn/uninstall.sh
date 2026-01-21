#!/bin/bash
set -e

NAMESPACE=default

echo "=== Driver Staging Uninstall ==="

echo ""
echo "Uninstalling Driver..."
helm uninstall driver -n "$NAMESPACE" 2>/dev/null && echo "Driver uninstalled." || echo "Driver not found, skipping."

echo ""
echo "=== Uninstall complete ==="
