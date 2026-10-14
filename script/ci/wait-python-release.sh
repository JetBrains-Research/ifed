#!/usr/bin/env bash
set -euo pipefail

source_sha=${1:?Usage: wait-python-release.sh <source-sha>}

for attempt in $(seq 1 240); do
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
  if [[ "$attempt" -eq 240 ]]; then
    echo "Timed out waiting for a successful Python release for $source_sha" >&2
    exit 1
  fi
  sleep 30
done
