#!/bin/sh
set -eu

BUCKET="${IFED_BUCKET_NAME:?}"
STORAGE_URL="${IFED_STORAGE_ENDPOINT:?}"
PREFIX="${IFED_STORAGE_PREFIX:-ifed}"
VERSION=$(cat /seed/bridge-version.txt)
ARCH=$(uname -m)
PLATFORM="linux-${ARCH}"
ARTIFACT_PATH="deps/pytorch-agent-bridge/${VERSION}/${PLATFORM}-cpu.tar.gz"

echo "Waiting for artifact storage..."
until wget -q --spider "${STORAGE_URL}/storage/v1/b?project=test-project" 2>/dev/null; do
  sleep 1
done

echo "Seeding bridge ${VERSION} (${PLATFORM}-cpu)..."
curl -sf -X POST \
  "${STORAGE_URL}/upload/storage/v1/b/${BUCKET}/o?uploadType=media&name=${PREFIX}/${ARTIFACT_PATH}" \
  -H "Content-Type: application/octet-stream" \
  --data-binary @/seed/bridge.tar.gz

curl -sf -X POST \
  "${STORAGE_URL}/upload/storage/v1/b/${BUCKET}/o?uploadType=media&name=${PREFIX}/${ARTIFACT_PATH}.sha256" \
  -H "Content-Type: text/plain" \
  --data-binary @/seed/bridge.sha256

echo "Bridge seeded: ${PREFIX}/${ARTIFACT_PATH}"
