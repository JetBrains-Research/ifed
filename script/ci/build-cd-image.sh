#!/usr/bin/env bash
set -euo pipefail
root=$(cd "$(dirname "$0")/../.." && pwd)
cd "$root"
target=$1
tag=$2
manifest=${IFED_DEPLOYABLES_JSON:-$root/build/ci/deployables.json}
recipe=$(jq -r --arg target "$target" '.deployables[$target].stgn // empty' "$manifest")
case "$recipe" in
  */stgn/upgrade.sh) module=${recipe%/stgn/upgrade.sh} ;;
  *) echo "Unsupported staging recipe for $target: $recipe" >&2; exit 1 ;;
esac
[[ -f "$root/$module/helm/defaults.yaml" ]] || exit 0
if [[ -f "$module/server/Dockerfile" ]]; then
  dockerfile="$module/server/Dockerfile"
elif [[ -f "$module/Dockerfile" ]]; then
  dockerfile="$module/Dockerfile"
else
  echo "No Dockerfile for image target: $target" >&2
  exit 1
fi
source "$root/script/common/upgrade.sh"
HELM_DIR="$root/$module/helm"
generate_image_tag "$tag"
args=(--build-arg "IFED_CMAKE_JOBS=${IFED_CMAKE_JOBS:-1}")
if [[ "$target" == executor && -n "${IFED_CANDIDATE_WHEELS:-}" ]]; then
  args+=(--build-arg IFED_WHEELS=candidate --build-context "candidatewheels=$IFED_CANDIDATE_WHEELS")
fi
if [[ "$target" == agent-hive ]]; then
  "$root/gradlew" :engine:pytorch:agent:computeBridgeVersion --no-configuration-cache
  context=$(mktemp -d)
  trap 'rm -rf "$context"' EXIT
  bash "$root/script/native/prepare-hive-bridge.sh" "$context"
  args+=(--build-arg IFED_BRIDGE=published --build-context "hivebridge=$context")
fi
ensure_image "$dockerfile" "${args[@]}"
