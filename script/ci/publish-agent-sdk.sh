#!/usr/bin/env bash
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/../.." && pwd)
version=$(tr -d '[:space:]' < "$ROOT/agent/VERSION")
for classifier in all sources; do
  artifact="$ROOT/agent/factory/build/libs/agent-factory-$version-$classifier.jar"
  if [ ! -s "$artifact" ]; then
    echo "Missing built agent SDK artifact: $artifact" >&2
    exit 1
  fi
done

# Publish the downloaded artifacts without rebuilding their diagnostic/native dependencies.
exec "$ROOT/gradlew" -p "$ROOT" :agent:factory:publish --no-configuration-cache \
  -x :agent:factory:shadowJar -x :agent:factory:sourcesJar "$@"
