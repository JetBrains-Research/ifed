#!/bin/bash
set -e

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

NAMESPACE=default
RELEASE_NAME=api-gate
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
HELM_DIR="${SCRIPT_DIR}/../helm"
IMAGE_REPO=$(grep -A2 '^image:' "${HELM_DIR}/defaults.yaml" | grep 'repository:' | awk '{print $2}')
IMAGE_URL="${IMAGE_REPO}:${IMAGE_TAG}"

echo "Checking if image exists: $IMAGE_URL"
if ! gcloud container images describe "$IMAGE_URL" >/dev/null 2>&1; then
  echo "Image not found in registry. Building and pushing: $IMAGE_URL"
  API_GATE_DIR="$SCRIPT_DIR/../.."
  cd "$API_GATE_DIR"
  docker build --platform linux/amd64 -t "$IMAGE_URL" .
  docker push "$IMAGE_URL"
  echo "Image built and pushed successfully"
  cd - >/dev/null
else
  echo "Image found in registry"
fi

echo "Deploying api-gate to staging with image tag: $IMAGE_TAG"

show_debug_info() {
  echo ""
  echo "=== Deployment failed. Showing debug information ==="
  echo ""
  echo "Pod status:"
  kubectl get pods -n $NAMESPACE -l app=api-gate
  echo ""
  echo "Recent events:"
  kubectl get events -n $NAMESPACE --sort-by='.lastTimestamp' | tail -20
  echo ""
  echo "Pod logs (if available):"
  POD=$(kubectl get pods -n $NAMESPACE -l app=api-gate -o jsonpath='{.items[0].metadata.name}' 2>/dev/null)
  if [ -n "$POD" ]; then
    echo "Logs from pod: $POD"
    kubectl logs -n $NAMESPACE "$POD" --tail=50 || echo "Could not retrieve logs"
  else
    echo "No pods found"
  fi
  echo ""
  echo "Pod descriptions:"
  kubectl describe pods -n $NAMESPACE -l app=api-gate | head -100
}

trap 'show_debug_info' ERR

helm upgrade --install $RELEASE_NAME "$SCRIPT_DIR/../helm" \
  --namespace $NAMESPACE \
  --values "$SCRIPT_DIR/../helm/defaults.yaml" \
  --values "$SCRIPT_DIR/values.yaml" \
  --set image.tag="$IMAGE_TAG" \
  --wait \
  --debug \
  --timeout 5m

echo ""
echo "Deployment successful!"
echo ""
echo "Pod status:"
kubectl get pods -n $NAMESPACE -l app=api-gate
echo ""
echo "Service endpoint:"
kubectl get svc -n $NAMESPACE api-gate
