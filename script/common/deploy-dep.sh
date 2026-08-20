#!/bin/bash
#
# Deploy a platform-specific dependency to the file repository.
# Versioned directories only — no current.txt pointer.
# Optionally mirrors to GCS when IFED_DEPS_GCS_BUCKET is set.
#
# Usage:
#   deploy-dep.sh <name> <version> <platform> <variant> <dir>
#
# Example:
#   deploy-dep.sh pytorch-agent-bridge 2.5.1 osx-aarch64 cpu ./build/native-libs
#
# Environment:
#   FEDOR_PUBLISH_TOKEN    — required, bearer token for the file repo
#   IFED_DEPS_BASE_URL     — optional (default: https://packages.jetbrains.team/files/p/fed/fedor/ifed)
#   IFED_DEPS_GCS_BUCKET   — required, GCS bucket for mirroring (set per env by the caller)
#   IFED_DEPS_GCS_PREFIX   — optional (default: empty), path prefix inside GCS bucket
#
# Repo layout after deploy:
#   {base_url}/deps/{name}/{version}/{platform}-{variant}.tar.gz
#   {base_url}/deps/{name}/{version}/{platform}-{variant}.tar.gz.sha256
#

set -euo pipefail

source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/gcloud-account.sh"

die() { echo "Error: $*" >&2; exit 1; }
sha256() { sha256sum "$1" 2>/dev/null || shasum -a 256 "$1"; }

# Retry curl on 5xx errors with exponential backoff.
# Usage: curl_retry <max_attempts> <curl args...>
curl_retry() {
  local max_attempts=$1; shift
  local attempt=1 wait_secs=5
  while true; do
    local http_code
    http_code=$(curl -o /dev/null -w '%{http_code}' -Ssf "$@" 2>/dev/null) && return 0
    if [[ "$http_code" =~ ^5[0-9]{2}$ ]] && (( attempt < max_attempts )); then
      echo "  HTTP $http_code — retrying in ${wait_secs}s (attempt $attempt/$max_attempts) ..."
      sleep "$wait_secs"
      (( attempt++ ))
      (( wait_secs = wait_secs * 2 > 60 ? 60 : wait_secs * 2 ))
    else
      return 1
    fi
  done
}

# --- Args ---
[[ $# -eq 5 ]] || die "Usage: $0 <name> <version> <platform> <variant> <dir>"

NAME=$1
VERSION=$2
PLATFORM=$3
VARIANT=$4
DIR=$5

[[ -d "$DIR" ]] || die "Not a directory: $DIR"
SAFE='^[A-Za-z0-9._-]+$'
[[ "$NAME"     =~ $SAFE ]] || die "Invalid NAME: $NAME"
[[ "$VERSION"  =~ $SAFE ]] || die "Invalid VERSION: $VERSION"
[[ "$PLATFORM" =~ $SAFE ]] || die "Invalid PLATFORM: $PLATFORM"
[[ "$VARIANT"  =~ $SAFE ]] || die "Invalid VARIANT: $VARIANT"
[[ -n "${FEDOR_PUBLISH_TOKEN:-}" ]] || die "FEDOR_PUBLISH_TOKEN is not set"

BASE_URL="${IFED_DEPS_BASE_URL:-https://packages.jetbrains.team/files/p/fed/fedor/ifed}"

# --- GCS mirror config ---
[[ -n "${IFED_DEPS_GCS_BUCKET:-}" ]] || die "IFED_DEPS_GCS_BUCKET is not set (e.g. ifed-stgn-deps, ifed-prod-deps)"
GCS_BUCKET="$IFED_DEPS_GCS_BUCKET"
GCS_PREFIX="${IFED_DEPS_GCS_PREFIX:-}"

gcs_path() {
  local path=$1
  if [[ -n "$GCS_PREFIX" ]]; then
    echo "gs://$GCS_BUCKET/$GCS_PREFIX/$path"
  else
    echo "gs://$GCS_BUCKET/$path"
  fi
}

# --- Create tarball ---
TARBALL=$(mktemp /tmp/dep-upload-XXXXXX)
SHA256_TXT=$(mktemp /tmp/dep-sha256-XXXXXX)
trap "rm -f $TARBALL $SHA256_TXT" EXIT

echo "Creating tarball from $DIR ..."
tar -chzf "$TARBALL" -C "$DIR" .
TARBALL_SIZE=$(stat -f%z "$TARBALL" 2>/dev/null || stat --printf="%s" "$TARBALL")
echo "Tarball: $((TARBALL_SIZE / 1024 / 1024)) MB"

# --- Upload ---
ARTIFACT_PATH="deps/$NAME/$VERSION/$PLATFORM-$VARIANT.tar.gz"
REMOTE_URL="$BASE_URL/$ARTIFACT_PATH"

echo "Uploading to $REMOTE_URL ..."
curl_retry 5 \
  -H "Authorization: Bearer $FEDOR_PUBLISH_TOKEN" \
  "$REMOTE_URL" \
  -T "$TARBALL" || die "Upload failed"

# --- Upload sha256.txt ---
SHA256=$(sha256 "$TARBALL" | awk '{print $1}')
echo "$SHA256" > "$SHA256_TXT"
SHA256_URL="$BASE_URL/$ARTIFACT_PATH.sha256"

echo "Uploading checksum ($SHA256) ..."
curl_retry 5 \
  -H "Authorization: Bearer $FEDOR_PUBLISH_TOKEN" \
  "$SHA256_URL" \
  -T "$SHA256_TXT" || die "Failed to upload sha256.txt"

# --- Mirror to GCS (optional) ---
command -v gsutil &>/dev/null || die "gsutil not found — required for GCS mirroring"
ensure_gcloud_account
echo "Mirroring to GCS (gs://$GCS_BUCKET) ..."
gsutil -q cp "$TARBALL" "$(gcs_path "$ARTIFACT_PATH")"
gsutil -q cp "$SHA256_TXT" "$(gcs_path "$ARTIFACT_PATH.sha256")"

echo ""
echo "Deployed: $NAME $VERSION ($PLATFORM-$VARIANT)"
echo "  HTTP:      $REMOTE_URL"
echo "  GCS:       $(gcs_path "$ARTIFACT_PATH")"
echo "  Checksum:  $SHA256"
