#!/usr/bin/env bash
set -euo pipefail

release_tag=$1
manifest_file=$2
expected_sha256=$3
case "$release_tag" in
  driver-pilot-v*) repository=ghcr.io/jetbrains-research/ifed-driver ;;
  assigner-pilot-v*) repository=ghcr.io/jetbrains-research/ifed-assigner ;;
  executor-pilot-v*) repository=ghcr.io/jetbrains-research/ifed-executor ;;
  agent-hive-pilot-v*) repository=ghcr.io/jetbrains-research/ifed-agent-hive ;;
  *) echo "Unsupported pilot release: $release_tag" >&2; exit 1 ;;
esac
tag_ref="$repository:manifest-$release_tag"
artifact_type=application/vnd.ifed.release-manifest.v1+json
work_dir="${RUNNER_TEMP:?}/public-manifest-$release_tag"

python3 script/release/manifest.py verify "$manifest_file" --sha256 "$expected_sha256"
jq -e --arg release "$release_tag" '.release == $release' "$manifest_file" >/dev/null
mkdir -p "$work_dir/source" "$work_dir/anonymous"
cp "$manifest_file" "$work_dir/source/release-manifest.json"
printf '%s' "${GHCR_TOKEN:?}" | oras login ghcr.io --username "${GITHUB_ACTOR:?}" --password-stdin >/dev/null

if digest=$(oras resolve "$tag_ref" 2>/dev/null); then
  [[ "$digest" =~ ^sha256:[0-9a-f]{64}$ ]]
  [[ $(oras manifest fetch "$tag_ref" | jq -er '.artifactType') == "$artifact_type" ]]
  oras pull "$tag_ref" --output "$work_dir/existing" >/dev/null
  cmp "$manifest_file" "$work_dir/existing/release-manifest.json"
else
  (cd "$work_dir/source" && oras push --artifact-type "$artifact_type" \
    --annotation org.opencontainers.image.source=https://github.com/JetBrains-Research/ifed --format json \
    "$tag_ref" "release-manifest.json:$artifact_type") > "$work_dir/push.json"
  digest=$(jq -er '.digest' "$work_dir/push.json")
  [[ "$digest" =~ ^sha256:[0-9a-f]{64}$ ]]
fi

printf '{"auths":{}}\n' > "$work_dir/anonymous-registry.json"
oras pull --registry-config "$work_dir/anonymous-registry.json" \
  "$repository@$digest" --output "$work_dir/anonymous" >/dev/null
cmp "$manifest_file" "$work_dir/anonymous/release-manifest.json"

echo "Public manifest: $repository@$digest"
echo "Manifest SHA-256: $expected_sha256"
if [[ -n "${GITHUB_OUTPUT:-}" ]]; then
  echo "ref=$repository@$digest" >> "$GITHUB_OUTPUT"
fi
if [[ -n "${GITHUB_STEP_SUMMARY:-}" ]]; then
  echo "Public manifest: $repository@$digest" >> "$GITHUB_STEP_SUMMARY"
  echo "Manifest SHA-256: $expected_sha256" >> "$GITHUB_STEP_SUMMARY"
fi
