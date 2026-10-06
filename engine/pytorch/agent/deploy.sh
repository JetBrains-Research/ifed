#!/bin/bash
#
# Build and deploy the PyTorch agent bridge native library.
# Version is derived from source inputs (architecture-independent).
# Skips build+upload if the artifact already exists in the repository.
#
# Usage:
#   ./deploy.sh [target] [--force]
#
# Targets:
#   macos         — build natively on macOS arm64 (default)
#   linux-x86_64  — cross-build for Linux x86_64 via Docker
#
# Flags:
#   --force         — redeploy even if the artifact already exists
#   --variant VAL   — "cpu" (default) or "cuda"
#
# Environment:
#   FEDOR_PUBLISH_TOKEN    — required (passed to deploy-dep.sh)
#   IFED_DEPS_BASE_URL     — optional (passed to deploy-dep.sh)
#   IFED_DEPS_GCS_BUCKET   — required (passed to deploy-dep.sh)
#   IFED_DEPS_GCS_PREFIX   — optional (passed to deploy-dep.sh)
#

set -euo pipefail

SCRIPT_DIR=$(cd "$(dirname "$0")" && pwd)
REPO_ROOT=$(realpath "$SCRIPT_DIR/../../..")
source "$REPO_ROOT/script/common/gcloud-account.sh"
source "$REPO_ROOT/script/common/publish-curl.sh"

NAME="pytorch-agent-bridge"
VARIANT="cpu"
FORCE=false
TARGET="macos"
NEXT_IS_VARIANT=false
for arg in "$@"; do
  if $NEXT_IS_VARIANT; then
    VARIANT="$arg"
    NEXT_IS_VARIANT=false
    continue
  fi
  case "$arg" in
    --force) FORCE=true ;;
    --variant) NEXT_IS_VARIANT=true ;;
    *) TARGET="$arg" ;;
  esac
done
BASE_URL="${IFED_DEPS_BASE_URL:-https://packages.jetbrains.team/files/p/fed/fedor/ifed}"

# Resolve platform from target
case "$TARGET" in
  macos)
    case "$(uname -s)-$(uname -m)" in
      Darwin-arm64)  PLATFORM="osx-aarch64" ;;
      *) echo "Error: macos build requires macOS arm64, got $(uname -s)-$(uname -m)" >&2; exit 1 ;;
    esac
    ;;
  linux-x86_64)
    PLATFORM="linux-x86_64"
    ;;
  *)
    echo "Error: unknown target '$TARGET'. Use 'macos' or 'linux-x86_64'." >&2
    exit 1
    ;;
esac

# Compute version from source inputs (same on any platform)
echo "Computing bridge version ..."
cd "$REPO_ROOT"
./gradlew :engine:pytorch:agent:computeBridgeVersion --no-configuration-cache
cd - > /dev/null

VERSION_FILE="$SCRIPT_DIR/build/generated-resources/bridge-version.txt"
if [[ ! -f "$VERSION_FILE" ]]; then
  echo "Error: bridge-version.txt not found: $VERSION_FILE" >&2
  exit 1
fi
VERSION=$(cat "$VERSION_FILE")
echo "Version: $VERSION"

if [[ -z "${IFED_BRIDGE_OUTPUT_DIR:-}" && -z "${IFED_DEPS_GCS_BUCKET:-}" ]]; then
  echo 'IFED_DEPS_GCS_BUCKET is required for deployment' >&2
  exit 1
fi

# Check if artifact already exists in BOTH the HTTP repo and the GCS mirror.
# Skipping when only one side has it leaves the other stale and the agents
# downstream see "Assigner returned 0 dependencies" — see the 161c1c8c incident.
ARTIFACT_REL_PATH="deps/$NAME/$VERSION/$PLATFORM-$VARIANT.tar.gz"
HTTP_TARBALL_URL="$BASE_URL/$ARTIFACT_REL_PATH"
HTTP_SHA_URL="$HTTP_TARBALL_URL.sha256"
if [[ -n "${IFED_DEPS_GCS_PREFIX:-}" ]]; then
  GCS_TARBALL_URI="gs://${IFED_DEPS_GCS_BUCKET:-ifed-stgn-deps}/$IFED_DEPS_GCS_PREFIX/$ARTIFACT_REL_PATH"
else
  GCS_TARBALL_URI="gs://${IFED_DEPS_GCS_BUCKET:-ifed-stgn-deps}/$ARTIFACT_REL_PATH"
fi
GCS_SHA_URI="$GCS_TARBALL_URI.sha256"

if [[ -n "${IFED_BRIDGE_OUTPUT_DIR:-}" && "$FORCE" != true ]]; then
  status=$(curl -sSL --head --retry 3 --retry-all-errors --connect-timeout 15 \
    --max-time 60 -o /dev/null -w '%{http_code}' "$HTTP_SHA_URL")
  case "$status" in
    200)
      mkdir -p "$IFED_BRIDGE_OUTPUT_DIR"
      archive="$IFED_BRIDGE_OUTPUT_DIR/$PLATFORM-$VARIANT.tar.gz"
      curl -fsSL --retry 3 --retry-all-errors "$HTTP_TARBALL_URL" -o "$archive"
      curl -fsSL --retry 3 --retry-all-errors "$HTTP_SHA_URL" -o "$archive.sha256"
      [[ "$(shasum -a 256 "$archive" | awk '{print $1}')" == "$(tr -d '[:space:]' < "$archive.sha256")" ]] || {
        echo 'Published bridge checksum mismatch' >&2; exit 1;
      }
      printf '%s\n' "$VERSION" > "$IFED_BRIDGE_OUTPUT_DIR/bridge-version.txt"
      echo "Reused published bridge: $VERSION ($PLATFORM-$VARIANT)"
      exit 0
      ;;
    404) ;;
    *) echo "Bridge lookup failed: HTTP $status" >&2; exit 1 ;;
  esac
fi

# Promote an existing copy across stores instead of rebuilding: the version is source-derived, so either store holds bit-for-bit what a rebuild would produce.
mirror_http_to_gcs() {
  echo "Promoting HTTP repo -> GCS (no rebuild) ..."
  local tmp; tmp=$(mktemp -d /tmp/dep-mirror-XXXXXX)
  if curl -sfL "$HTTP_TARBALL_URL" -o "$tmp/tarball" \
    && curl -sfL "$HTTP_SHA_URL" -o "$tmp/sha256" \
    && gsutil -q cp "$tmp/tarball" "$GCS_TARBALL_URI" \
    && gsutil -q cp "$tmp/sha256" "$GCS_SHA_URI"; then
    rm -rf "$tmp"
    echo "Mirrored: $NAME $VERSION ($PLATFORM-$VARIANT) HTTP -> GCS"
  else
    rm -rf "$tmp"
    echo "Error: HTTP -> GCS mirror failed" >&2; exit 1
  fi
}
mirror_gcs_to_http() {
  require_publish_token || exit 1
  echo "Promoting GCS -> HTTP repo (no rebuild) ..."
  local tmp; tmp=$(mktemp -d /tmp/dep-mirror-XXXXXX)
  if gsutil -q cp "$GCS_TARBALL_URI" "$tmp/tarball" \
    && gsutil -q cp "$GCS_SHA_URI" "$tmp/sha256" \
    && publish_curl -Ssf "$HTTP_TARBALL_URL" -T "$tmp/tarball" \
    && publish_curl -Ssf "$HTTP_SHA_URL" -T "$tmp/sha256"; then
    rm -rf "$tmp"
    echo "Mirrored: $NAME $VERSION ($PLATFORM-$VARIANT) GCS -> HTTP"
  else
    rm -rf "$tmp"
    echo "Error: GCS -> HTTP mirror failed" >&2; exit 1
  fi
}

if [[ "$FORCE" != true && -z "${IFED_BRIDGE_OUTPUT_DIR:-}" ]]; then
  http_ok=false
  gcs_ok=false
  ensure_gcloud_account
  curl -sfI "$HTTP_SHA_URL" > /dev/null 2>&1 && http_ok=true
  gsutil -q stat "$GCS_SHA_URI" 2>/dev/null && gcs_ok=true
  if $http_ok && $gcs_ok; then
    echo "Already deployed: $NAME $VERSION ($PLATFORM-$VARIANT)"
    exit 0
  fi
  if $http_ok && ! $gcs_ok; then
    echo "Found in HTTP repo but missing from GCS ($GCS_SHA_URI)."
    mirror_http_to_gcs
    exit 0
  elif ! $http_ok && $gcs_ok; then
    echo "Found in GCS but missing from HTTP repo ($HTTP_SHA_URL)."
    mirror_gcs_to_http
    exit 0
  fi
fi

# Build
case "$TARGET" in
  macos)
    BUILD_DIR="$SCRIPT_DIR/build/native-libs"
    echo "Building native libs for $PLATFORM ..."
    cd "$REPO_ROOT"
    ./gradlew :engine:pytorch:agent:copyLibtorchDeps --no-configuration-cache
    cd - > /dev/null
    if [[ ! -d "$BUILD_DIR" ]]; then
      echo "Error: build output not found: $BUILD_DIR" >&2
      exit 1
    fi
    ;;

  linux-x86_64)
    if [[ "$VARIANT" == "cuda" ]]; then
      DOCKERFILE="$SCRIPT_DIR/Dockerfile.linux-cuda-build"
      IMAGE_TAG="ifed-pytorch-linux-cuda-build"
    else
      DOCKERFILE="$SCRIPT_DIR/Dockerfile.linux-build"
      IMAGE_TAG="ifed-pytorch-linux-build"
    fi
    echo "Building native libs for $PLATFORM ($VARIANT) in Docker ..."
    # Retain completed layers across transient build failures.
    build_attempt=1
    max_build_attempts=2
    until bash "$REPO_ROOT/script/common/docker-build.sh" "bridge-$PLATFORM-$VARIANT" --load \
        --platform linux/amd64 \
        --build-arg "IFED_CMAKE_JOBS=${IFED_CMAKE_JOBS:-1}" \
        -f "$DOCKERFILE" \
        -t "$IMAGE_TAG" \
        "$REPO_ROOT"; do
      if [[ $build_attempt -ge $max_build_attempts ]]; then
        echo "Error: docker build failed after $build_attempt attempts" >&2
        exit 1
      fi
      build_attempt=$((build_attempt + 1))
      echo "docker build failed, retrying (attempt $build_attempt/$max_build_attempts) ..."
      sleep 5
    done
    BUILD_DIR=$(mktemp -d /tmp/pytorch-linux-build-XXXXXX)
    BUILD_DIR_IS_TEMP=true
    trap 'rm -rf "$BUILD_DIR"' EXIT
    CONTAINER_ID=$(docker create --platform linux/amd64 "$IMAGE_TAG")
    docker cp "$CONTAINER_ID:/workspace/engine/pytorch/agent/build/native-libs/." "$BUILD_DIR"
    docker rm "$CONTAINER_ID" > /dev/null
    if [[ -z "$(ls -A "$BUILD_DIR")" ]]; then
      echo "Error: no native libs extracted from Docker build" >&2
      exit 1
    fi
    echo "Extracted native libs:"
    ls -la "$BUILD_DIR"
    ;;
esac

echo ""

# The agent loads only the JNI bridge at runtime; the *_play bridge is a tool-only
# artifact (ifed task play via ctypes). Keep it out of the deployed agent tarball.
PLAY_STASH=$(mktemp -d /tmp/pytorch-agent-play-stash-XXXXXX)
restore_play() { { [[ -d "$BUILD_DIR" ]] && mv "$PLAY_STASH"/*_play-* "$BUILD_DIR"/ 2>/dev/null; } || true; rm -rf "$PLAY_STASH"; }
trap 'restore_play; [[ "${BUILD_DIR_IS_TEMP:-false}" == true ]] && rm -rf "$BUILD_DIR"' EXIT
mv "$BUILD_DIR"/*_play-* "$PLAY_STASH"/ 2>/dev/null || true

if [[ -n "${IFED_BRIDGE_OUTPUT_DIR:-}" ]]; then
  mkdir -p "$IFED_BRIDGE_OUTPUT_DIR"
  archive="$IFED_BRIDGE_OUTPUT_DIR/$PLATFORM-$VARIANT.tar.gz"
  tar -chzf "$archive" -C "$BUILD_DIR" .
  shasum -a 256 "$archive" | awk '{print $1}' > "$archive.sha256"
  printf '%s\n' "$VERSION" > "$IFED_BRIDGE_OUTPUT_DIR/bridge-version.txt"
  exit 0
fi

"$REPO_ROOT/script/common/deploy-dep.sh" "$NAME" "$VERSION" "$PLATFORM" "$VARIANT" "$BUILD_DIR"
