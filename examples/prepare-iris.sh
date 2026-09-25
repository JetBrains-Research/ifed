#!/usr/bin/env bash
set -euo pipefail
if [[ ! -f iris.parquet ]]; then
  temporary=$(mktemp ./iris.parquet.XXXXXX)
  trap 'rm -f "$temporary"' EXIT
  curl --fail --silent --show-error --location --output "$temporary" \
    'https://huggingface.co/datasets/hitorilabs/iris/resolve/main/data/train-00000-of-00001-e6f8777399c691a5.parquet'
  mv "$temporary" iris.parquet
fi
