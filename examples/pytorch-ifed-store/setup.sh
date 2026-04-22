#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "$0")"

# Create the IFED datastore from datasets.yaml
if [[ -d datasets ]]; then
  echo "Datastore already exists, recreating..."
  rm -rf datasets
fi

ifed data store datasets.yaml

echo ""
echo "Datastore contents:"
ifed data list datasets
