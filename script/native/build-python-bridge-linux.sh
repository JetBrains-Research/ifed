#!/bin/sh
set -eu

platform=$1
image=$2
source_dir=$3
output=$4
entry=$5
scripts=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
out_dir=$(dirname "$output")
mkdir -p "$out_dir"

case "$platform" in
  linux/amd64) image_platform=linux/amd64 ;;
  linux/arm64) image_platform=linux/arm64 ;;
  *) echo "Unsupported bridge platform: $platform" >&2; exit 1 ;;
esac
inspect_image() {
  docker image inspect --platform "$platform" \
    --format '{{.Os}}/{{.Architecture}} {{if .Descriptor}}{{index .RepoDigests 0}}{{else}}{{.Id}}{{end}}' "$image" 2>/dev/null ||
    docker image inspect --format '{{.Os}}/{{.Architecture}} {{.Id}}' "$image" 2>/dev/null
}
image_info=$(inspect_image || true)
attempt=1
while [ "${image_info%% *}" != "$image_platform" ]; do
  if docker pull --platform "$platform" "$image"; then
    image_info=$(inspect_image || true)
    [ "${image_info%% *}" = "$image_platform" ] && break
  fi
  if [ "$attempt" -ge 3 ]; then
    echo "Error: could not pull $image for $platform after $attempt attempts" >&2
    exit 1
  fi
  sleep "$((attempt * 2))"
  attempt=$((attempt + 1))
done
# Pin the image reference so a concurrent pull for another architecture cannot switch it.
image_ref=${image_info#* }

docker run --rm --pull=never --platform "$platform" \
  -v "$source_dir:/src:ro" -v "$out_dir:/out" -v "$scripts:/build-scripts:ro" \
  "$image_ref" sh -c 'sh /build-scripts/compile-python-bridge.sh install && sh /build-scripts/compile-python-bridge.sh compile /src "$1" "/out/$2"' \
  sh "$entry" "$(basename "$output")"
