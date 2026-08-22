#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"

DIST=../../engine/pytorch/python/dist

# Prefer wheels built from this checkout, fall back to the published ones. A lock resolved
# against the registry pins the local build away, so drop it before switching over.
SYNC=()
if ls "$DIST"/ifed_sdk-*.whl >/dev/null 2>&1; then
  echo "Using ifed wheels from $DIST"
  export UV_FIND_LINKS="$DIST"
  grep -q 'engine/pytorch/python/dist' uv.lock 2>/dev/null || rm -f uv.lock
  # A rebuilt wheel keeps its version, and uv skips a package it already has at that version.
  # Names not in this project are ignored, so the whole dist can be listed.
  while read -r pkg; do SYNC+=(--reinstall-package "$pkg"); done < <(
    ls "$DIST"/*.whl | sed -E 's#.*/([a-z0-9_]+)-[0-9].*#\1#' | tr '_' '-' | sort -u
  )
elif grep -q 'engine/pytorch/python/dist' uv.lock 2>/dev/null; then
  # Switching back: a lock pinned to wheels that are gone cannot resolve at all.
  rm -f uv.lock
fi
uv sync ${SYNC+"${SYNC[@]}"}

if [[ ! -f iris.parquet ]]; then
  echo "Downloading Iris parquet..."
  curl -sL -o iris.parquet \
    'https://huggingface.co/datasets/hitorilabs/iris/resolve/main/data/train-00000-of-00001-e6f8777399c691a5.parquet'
  echo "Created iris.parquet"
fi
