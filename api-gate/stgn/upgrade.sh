#!/bin/bash
set -e

source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/../../script/common/upgrade-common.sh"

# Generate image tag from git info if not provided
if [ -z "$1" ]; then
  BRANCH=$(git rev-parse --abbrev-ref HEAD | sed 's/[\/:]/-/g')
  COMMIT=$(git rev-parse --short HEAD)
  if ! git diff --quiet; then
    DIRTY_HASH=$(git diff | md5sum | cut -c1-8)
    IMAGE_TAG="${BRANCH}-${COMMIT}-dirty-${DIRTY_HASH}"
  else
    IMAGE_TAG="${BRANCH}-${COMMIT}"
  fi
else
  IMAGE_TAG="$1"
fi

# Validate image tag doesn't contain invalid characters
if [[ "$IMAGE_TAG" == *"/"* ]] || [[ "$IMAGE_TAG" == *":"* ]]; then
  echo "Error: Image tag contains invalid characters (/ or :): $IMAGE_TAG"
  echo "Please provide a valid image tag or fix the branch name"
  exit 1
fi

RELEASE_NAME=api-gate
HELM_DIR="${SCRIPT_DIR}/../helm"
IMAGE_REPO=$(grep -A2 '^image:' "${HELM_DIR}/defaults.yaml" | grep 'repository:' | awk '{print $2}')
IMAGE_URL="${IMAGE_REPO}:${IMAGE_TAG}"

echo "Checking if image exists: $IMAGE_URL"
if ! gcloud container images describe "$IMAGE_URL" >/dev/null 2>&1; then
  echo "Image not found in registry. Building and pushing: $IMAGE_URL"
  API_GATE_DIR="$SCRIPT_DIR/.."
  cd "$API_GATE_DIR"
  docker build --platform linux/amd64 -t "$IMAGE_URL" .
  docker push "$IMAGE_URL"
  echo "Image built and pushed successfully"
  cd - >/dev/null
else
  echo "Image found in registry"
fi

echo "Deploying api-gate to staging with image tag: $IMAGE_TAG"

POD_SELECTOR="app=api-gate"

trap 'show_debug_info' ERR

helm upgrade --install $RELEASE_NAME "$SCRIPT_DIR/../helm" \
  --namespace $NAMESPACE \
  --values "$SCRIPT_DIR/../helm/defaults.yaml" \
  --values "$SCRIPT_DIR/values.yaml" \
  --set image.tag="$IMAGE_TAG" \
  --atomic \
  --wait \
  --timeout 5m

echo ""
echo "Deployment successful!"
echo "Pod status:"
kubectl get pods -n $NAMESPACE -l app=api-gate
