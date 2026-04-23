#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"

if [[ -f iris.parquet ]]; then
  echo "iris.parquet already exists"
else
  echo "Downloading Iris parquet..."
  curl -sL -o iris.parquet \
    'https://huggingface.co/datasets/hitorilabs/iris/resolve/main/data/train-00000-of-00001-e6f8777399c691a5.parquet'
  echo "Created iris.parquet"
fi

# Create the IFED datastore from datasets.yaml
if [[ -d datasets ]]; then
  echo "Datastore already exists, recreating..."
  rm -rf datasets
fi

ifed data store datasets.yaml

echo ""
echo "Datastore contents:"
ifed data list datasets
