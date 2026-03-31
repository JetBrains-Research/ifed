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
#   IFED_DEPS_GCS_BUCKET   — optional (passed to deploy-dep.sh)
#   IFED_DEPS_GCS_PREFIX   — optional (passed to deploy-dep.sh)
#

set -euo pipefail

SCRIPT_DIR=$(cd "$(dirname "$0")" && pwd)
REPO_ROOT=$(realpath "$SCRIPT_DIR/../../..")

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

# Check if artifact already exists
ARTIFACT_URL="$BASE_URL/deps/$NAME/$VERSION/$PLATFORM-$VARIANT.tar.gz.sha256"
if [[ "$FORCE" != true ]] && curl -sfI "$ARTIFACT_URL" > /dev/null 2>&1; then
  echo "Already deployed: $NAME $VERSION ($PLATFORM-$VARIANT)"
  exit 0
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
    docker build \
      --platform linux/amd64 \
      -f "$DOCKERFILE" \
      -t "$IMAGE_TAG" \
      "$REPO_ROOT"
    BUILD_DIR=$(mktemp -d /tmp/pytorch-linux-build-XXXXXX)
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
exec "$REPO_ROOT/script/common/deploy-dep.sh" "$NAME" "$VERSION" "$PLATFORM" "$VARIANT" "$BUILD_DIR"
