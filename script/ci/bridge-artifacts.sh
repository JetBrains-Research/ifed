#!/usr/bin/env bash
set -euo pipefail
mode=$1
artifacts=$2
root=$(cd "$(dirname "$0")/../.." && pwd)
source "$root/script/common/gcloud-account.sh"
source "$root/script/common/publish-curl.sh"
[[ "$mode" == stage || "$mode" == publish ]] || exit 1
version=$(cat "$artifacts/bridge-version.txt")
[[ "$version" =~ ^[0-9a-f]{8}$ ]] || exit 1
for archive in "$artifacts"/*.tar.gz; do
  [[ -f "$archive" ]] || { echo 'No bridge candidates found' >&2; exit 1; }
  checksum=$(cat "$archive.sha256")
  [[ "$checksum" =~ ^[0-9a-f]{64}$ ]] || exit 1
  [[ "$(shasum -a 256 "$archive" | awk '{print $1}')" == "$checksum" ]] || { echo 'Bridge checksum mismatch' >&2; exit 1; }
done
for archive in "$artifacts"/*.tar.gz; do
  relative="deps/pytorch-agent-bridge/$version/$(basename "$archive")"
  if [[ "$mode" == stage ]]; then
    ensure_gcloud_account
    gsutil -q cp "$archive" "gs://ifed-stgn-deps/$relative"
    gsutil -q cp "$archive.sha256" "gs://ifed-stgn-deps/$relative.sha256"
  else
    base=${IFED_DEPS_BASE_URL:?IFED_DEPS_BASE_URL is required for file-repository publishing}
    status=$(curl -sSL --head --retry 3 --retry-all-errors --connect-timeout 15 \
      --max-time 60 -o /dev/null -w '%{http_code}' "$base/$relative.sha256")
    case "$status" in
      200)
        published=$(curl -fsSL --retry 3 --retry-all-errors "$base/$relative.sha256")
        [[ "$published" == "$(cat "$archive.sha256")" ]] || { echo 'Published bridge is immutable; checksum differs' >&2; exit 1; }
        echo "Already published: $relative"
        continue
        ;;
      404) ;;
      *) echo "Publication lookup failed: HTTP $status" >&2; exit 1 ;;
    esac
    require_publish_token
    publish_curl -fsS --retry 3 --retry-all-errors -T "$archive" "$base/$relative"
    publish_curl -fsS --retry 3 --retry-all-errors -T "$archive.sha256" "$base/$relative.sha256"
  fi
done
