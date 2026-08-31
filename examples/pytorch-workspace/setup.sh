#!/usr/bin/env bash
# The plan imports a workspace member (iris_shared), which resolves as an ordinary import
# only once uv has installed the members editable. A bare `uv sync` here installs nothing:
# the workspace root declares no dependencies and is not itself a package.
set -uo pipefail
cd "$(dirname "$0")"

# simulation.yaml names './iris.parquet', which resolves against the task directory, not this one.
if [[ ! -f task-a/iris.parquet ]]; then
  echo "Downloading Iris parquet..."
  curl -sL -o task-a/iris.parquet \
    'https://huggingface.co/datasets/hitorilabs/iris/resolve/main/data/train-00000-of-00001-e6f8777399c691a5.parquet'
  echo "Created task-a/iris.parquet"
fi

uv sync --all-packages >/dev/null 2>&1
