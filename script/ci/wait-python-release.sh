#!/usr/bin/env bash
set -euo pipefail

source_sha=${1:?Usage: wait-python-release.sh <source-sha>}

# A prior release covers this commit when its wheel inputs are identical.
release_inputs=(
  .github/workflows/publish-python.yaml
  build.gradle.kts
  buildSrc
  engine/pytorch/agent
  engine/pytorch/python
  gradle
  gradle.properties
  gradlew
  gradlew.bat
  script/ci/check-python-release.py
  script/ci/generate-agent-wheel-notices.py
  script/ci/native-bridge.py
  script/common/docker-build.sh
  settings.gradle.kts
)
successful_runs=$(gh run list --workflow publish-python.yaml --branch main --status success \
  --limit 100 --json databaseId,headSha)
while IFS=$'\t' read -r run_id release_sha; do
  [[ -n "$release_sha" ]] || continue
  if git merge-base --is-ancestor "$release_sha" "$source_sha" &&
    git diff --quiet "$release_sha" "$source_sha" -- "${release_inputs[@]}"; then
    echo "Python release run $run_id verified unchanged wheel inputs for $source_sha"
    exit 0
  fi
done < <(jq -r '.[] | [.databaseId, .headSha] | @tsv' <<< "$successful_runs")

for attempt in $(seq 1 660); do
  runs=$(gh run list --workflow publish-python.yaml --branch main --commit "$source_sha" \
    --limit 20 --json databaseId,status,conclusion)
  if jq -e 'any(.[]; .conclusion == "success")' <<< "$runs" >/dev/null; then
    echo "Python release verified for $source_sha"
    exit 0
  fi
  failed=$(jq -r '[.[] | select(.status == "completed" and (.conclusion == "failure" or .conclusion == "cancelled")) | .databaseId] | first // empty' <<< "$runs")
  if [[ -n "$failed" ]]; then
    echo "Python release run $failed failed for $source_sha" >&2
    exit 1
  fi
  if [[ "$attempt" -eq 660 ]]; then
    echo "Timed out waiting for a successful Python release for $source_sha" >&2
    exit 1
  fi
  sleep 30
done
