#!/usr/bin/env bash
set -euo pipefail

image=$1
docker run --rm --entrypoint sh "$image" -c '
  test -s /app/LICENSE
  test -s /app/THIRD_PARTY_NOTICES.txt
  test -s /app/licenses/assigner-license-inventory.json
  test -s /app/licenses/assigner-embedded-notices.txt
  test -s /app/licenses/SOURCES.txt
  test -s /usr/share/doc/tini/copyright
  test -d /opt/java/openjdk/legal
'
container=$(docker create "$image")
trap 'docker rm "$container" >/dev/null' EXIT
docker cp "$container:/app" "$RUNNER_TEMP/assigner-app"
app="$RUNNER_TEMP/assigner-app"
java script/release/ScanHostedMarkers.java "$app/app.jar"
if grep -aREq 'ifed\.jbf\.app|packages\.jetbrains\.team' "$app/LICENSE" "$app/THIRD_PARTY_NOTICES.txt" "$app/licenses"; then
  echo 'Hosted marker in assigner legal files' >&2
  exit 1
fi
