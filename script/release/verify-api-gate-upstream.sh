#!/usr/bin/env bash
set -euo pipefail

root=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
image_file="$root/api-gate/upstream-image.json"
version=$(jq -er '.version' "$image_file")
ref=$(jq -er '.ref' "$image_file")
[[ "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]
[[ "$ref" =~ ^docker\.io/library/traefik@sha256:[0-9a-f]{64}$ ]]

anonymous_config=$(mktemp -d)
trap 'rm -f "$anonymous_config/config.json" "$anonymous_config/version.txt"; rmdir "$anonymous_config"' EXIT
printf '{"auths":{}}\n' > "$anonymous_config/config.json"
DOCKER_CONFIG="$anonymous_config" docker pull --platform linux/amd64 "$ref"
docker run --rm --platform linux/amd64 --entrypoint traefik "$ref" version > "$anonymous_config/version.txt"
grep -Fx "Version:      $version" "$anonymous_config/version.txt"
grep -Fx 'OS/Arch:      linux/amd64' "$anonymous_config/version.txt"
docker run --rm --platform linux/amd64 --entrypoint sh "$ref" -c 'test ! -e /etc/traefik/dynamic.yml'
