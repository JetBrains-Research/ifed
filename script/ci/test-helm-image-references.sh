#!/usr/bin/env bash
set -euo pipefail

root=$(cd "$(dirname "$0")/../.." && pwd)
digest=$(printf 'a%.0s' {1..64})
charts=(agent/hive api-gate assigner auth/apikey auth/bearer auth/forward driver executor meter)

for chart in "${charts[@]}"; do
  path="$root/$chart/helm"
  tag=$(helm template ifed "$path" -f "$path/defaults.yaml" \
    --set-string image.repository=ghcr.io/jetbrains-research/ifed-check \
    --set-string image.tag=build-123 --set-string image.digest=)
  grep -Fq 'image: "ghcr.io/jetbrains-research/ifed-check:build-123"' <<< "$tag"

  pinned=$(helm template ifed "$path" -f "$path/defaults.yaml" \
    --set-string image.repository=ghcr.io/jetbrains-research/ifed-check \
    --set-string image.tag=build-123 --set-string "image.digest=$digest")
  grep -Fq "image: \"ghcr.io/jetbrains-research/ifed-check@sha256:$digest\"" <<< "$pinned"

  if helm template ifed "$path" -f "$path/defaults.yaml" \
    --set-string image.repository=ghcr.io/jetbrains-research/ifed-check \
    --set-string image.digest=invalid > /dev/null 2>&1; then
    echo "Invalid image digest accepted by $chart" >&2
    exit 1
  fi
done

upstream=$(jq -er '.ref' "$root/api-gate/upstream-image.json")
default_gateway=$(helm template ifed "$root/api-gate/helm" -f "$root/api-gate/helm/defaults.yaml")
grep -Fq "image: \"$upstream\"" <<< "$default_gateway"
