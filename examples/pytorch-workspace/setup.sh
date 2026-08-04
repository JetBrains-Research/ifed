#!/usr/bin/env bash
# Both member tasks read ./iris.parquet, referenced from their simulation.yaml.
set -euo pipefail
cd "$(dirname "$0")"

URL='https://huggingface.co/datasets/hitorilabs/iris/resolve/main/data/train-00000-of-00001-e6f8777399c691a5.parquet'
for t in task-a task-b; do
  if [[ ! -f "$t/iris.parquet" ]]; then
    echo "Downloading Iris parquet for $t..."
    curl -sL -o "$t/iris.parquet" "$URL"
  fi
done
