: "${NAMESPACE:=default}"
: "${GCP_PROJECT:=jetbrains-fed-compute}"
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[1]}")" && pwd)"
REPO_ROOT="$(git rev-parse --show-toplevel)"
HELM_DIR="${SCRIPT_DIR}/../helm"

generate_image_tag() {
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

  if [[ "$IMAGE_TAG" == *"/"* ]] || [[ "$IMAGE_TAG" == *":"* ]]; then
    echo "Error: Image tag contains invalid characters (/ or :): $IMAGE_TAG"
    echo "Please provide a valid image tag or fix the branch name"
    exit 1
  fi

  IMAGE_REPO=$(grep -A2 '^image:' "${HELM_DIR}/defaults.yaml" | grep 'repository:' | awk '{print $2}')
  IMAGE_URL="${IMAGE_REPO}:${IMAGE_TAG}"
}

ensure_image() {
  _require_var IMAGE_URL
  local dockerfile="${1:-Dockerfile}"
  echo "Checking if image exists: $IMAGE_URL"
  if ! gcloud container images describe "$IMAGE_URL" >/dev/null 2>&1; then
    echo "Image not found in registry. Building and pushing: $IMAGE_URL"
    cd "$REPO_ROOT" || exit 1
    docker build --platform linux/amd64 -t "$IMAGE_URL" -f "$dockerfile" .
    docker push "$IMAGE_URL"
    echo "Image built and pushed successfully"
    cd - >/dev/null || exit 1
  else
    echo "Image found in registry"
  fi
}

# Fail if the image is not already in the registry. Used by prod deploys,
# which promote existing stgn images rather than building new ones.
require_image() {
  _require_var IMAGE_URL
  echo "Verifying image exists in registry: $IMAGE_URL"
  if ! gcloud container images describe "$IMAGE_URL" >/dev/null 2>&1; then
    echo "Error: image not found in registry: $IMAGE_URL" >&2
    echo "Prod deploys do not build images. Deploy to stgn first to publish the image," >&2
    echo "then re-run this script (optionally pass an explicit tag as the first argument)." >&2
    exit 1
  fi
  echo "Image verified."
}

: "${IFED_STGN_CLUSTER_NAME:=ifed-stgn}"
: "${IFED_STGN_CLUSTER_ZONE:=europe-west4-a}"
: "${IFED_STGN_CLUSTER_PROJECT:=jetbrains-fed-compute}"

# Determine which image tag to promote to prod. Precedence:
#   1. Explicit tag passed as $1 to the script (caller forwards to resolve_promotion_tag).
#   2. The tag currently running in stgn for the same release (discovered via a
#      temporary KUBECONFIG so the active prod kubectl context is not disturbed).
# Sets IMAGE_TAG and IMAGE_URL on success.
# Requires POD_SELECTOR (used as a label selector against the stgn cluster).
resolve_promotion_tag() {
  _require_var POD_SELECTOR
  local override="${1:-}"
  if [ -n "$override" ]; then
    IMAGE_TAG="$override"
    echo "Using override image tag: $IMAGE_TAG"
  else
    echo "Discovering image currently deployed in stgn (cluster: $IFED_STGN_CLUSTER_NAME)..."
    local tmp_kubeconfig
    tmp_kubeconfig=$(mktemp)
    local stgn_image=""
    if KUBECONFIG="$tmp_kubeconfig" gcloud container clusters get-credentials \
         "$IFED_STGN_CLUSTER_NAME" \
         --zone "$IFED_STGN_CLUSTER_ZONE" \
         --project "$IFED_STGN_CLUSTER_PROJECT" \
         --quiet >/dev/null 2>&1; then
      stgn_image=$(KUBECONFIG="$tmp_kubeconfig" kubectl get deploy \
        -l "$POD_SELECTOR" -n "$NAMESPACE" \
        -o jsonpath='{.items[0].spec.template.spec.containers[0].image}' 2>/dev/null || true)
    fi
    rm -f "$tmp_kubeconfig"
    if [ -z "$stgn_image" ]; then
      echo "Error: could not discover image in stgn (selector=$POD_SELECTOR, namespace=$NAMESPACE)." >&2
      echo "Is the service deployed in stgn, and do you have credentials for the stgn cluster?" >&2
      echo "Or pass an explicit tag: ./<service>/prod/upgrade.sh <image-tag>" >&2
      exit 1
    fi
    IMAGE_TAG="${stgn_image##*:}"
    echo "Promoting stgn image: $stgn_image"
  fi

  IMAGE_REPO=$(grep -A2 '^image:' "${HELM_DIR}/defaults.yaml" | grep 'repository:' | awk '{print $2}')
  IMAGE_URL="${IMAGE_REPO}:${IMAGE_TAG}"
}

helm_deploy() {
  _require_var RELEASE_NAME IMAGE_TAG
  echo "Deploying $RELEASE_NAME to ${IFED_ENV:-unknown} with image tag: $IMAGE_TAG"
  helm upgrade --install "$RELEASE_NAME" "$HELM_DIR" \
    --namespace "$NAMESPACE" \
    --values "$HELM_DIR/defaults.yaml" \
    --values "$SCRIPT_DIR/values.yaml" \
    --set image.tag="$IMAGE_TAG" \
    --atomic \
    --wait \
    --timeout 5m
}

helm_uninstall() {
  _require_var RELEASE_NAME
  echo "=== ${RELEASE_NAME} ${IFED_ENV:-unknown} Uninstall ==="
  echo ""
  echo "Uninstalling ${RELEASE_NAME}..."
  helm uninstall "$RELEASE_NAME" -n "$NAMESPACE" 2>/dev/null \
    && echo "${RELEASE_NAME} uninstalled." \
    || echo "${RELEASE_NAME} not found, skipping."
  echo ""
  echo "=== Uninstall complete ==="
}

# Guardrail for prod deploys. Aborts unless:
#   - current branch is main
#   - working tree is clean (no staged, unstaged, or untracked changes)
#   - kubectl current-context refers to the ifed-prod cluster
# Bypass for emergencies only: IFED_PROD_SKIP_PREFLIGHT=1
prod_preflight() {
  if [ "${IFED_PROD_SKIP_PREFLIGHT:-0}" = "1" ]; then
    echo "WARNING: prod preflight skipped (IFED_PROD_SKIP_PREFLIGHT=1)." >&2
    return 0
  fi

  local branch
  branch=$(git -C "$REPO_ROOT" rev-parse --abbrev-ref HEAD 2>/dev/null) || {
    echo "prod preflight: not a git repository at $REPO_ROOT" >&2
    exit 1
  }
  if [ "$branch" != "main" ]; then
    echo "prod preflight: refusing to deploy from branch '$branch' — prod deploys only from 'main'." >&2
    exit 1
  fi

  if ! git -C "$REPO_ROOT" diff --quiet HEAD 2>/dev/null \
      || [ -n "$(git -C "$REPO_ROOT" status --porcelain 2>/dev/null)" ]; then
    echo "prod preflight: refusing to deploy with a dirty working tree. Commit or stash local changes first." >&2
    git -C "$REPO_ROOT" status --short >&2
    exit 1
  fi

  local ctx
  ctx=$(kubectl config current-context 2>/dev/null) || {
    echo "prod preflight: no current kubectl context. Run 'gcloud container clusters get-credentials ifed-prod --zone ...'." >&2
    exit 1
  }
  if ! echo "$ctx" | grep -q "ifed-prod"; then
    echo "prod preflight: current kubectl context '$ctx' does not look like prod (expected to contain 'ifed-prod')." >&2
    exit 1
  fi

  echo "prod preflight OK: branch=main, clean tree, kubectl context=$ctx"
}

show_success() {
  _require_var POD_SELECTOR
  echo ""
  echo "=== Deployment successful! ==="
  echo ""
  echo "Pod status:"
  kubectl get pods -n "$NAMESPACE" -l "$POD_SELECTOR"
  if [ "${SHOW_SERVICES:-false}" = "true" ]; then
    echo ""
    echo "Services:"
    kubectl get svc -n "$NAMESPACE" -l "$POD_SELECTOR"
  fi
}

show_debug_info() {
  _require_var POD_SELECTOR
  echo ""
  echo "=== Deployment failed. Showing debug information ==="
  echo ""
  echo "Pod status:"
  kubectl get pods -n "$NAMESPACE" -l "$POD_SELECTOR"
  echo ""
  echo "Recent events:"
  kubectl get events -n "$NAMESPACE" --sort-by='.lastTimestamp' | tail -20
  echo ""
  local log_selector="${LOG_SELECTOR:-$POD_SELECTOR}"
  echo "Logs (selector: $log_selector):"
  kubectl logs -n "$NAMESPACE" -l "$log_selector" --tail=50 2>/dev/null || echo "No logs available"
  echo ""
  echo "Pod descriptions:"
  kubectl describe pods -n "$NAMESPACE" -l "$POD_SELECTOR" | head -100
}

sync_gcp_secret() {
  _require_var GCP_SECRET_NAME K8S_SECRET_NAME K8S_SECRET_KEY
  _fetch_gcp_secret
  _K8S_SECRET_ARGS=("--from-literal=$K8S_SECRET_KEY=$_GCP_SECRET_DATA")
  _apply_k8s_secret
}

sync_gcp_secret_json() {
  _require_var GCP_SECRET_NAME K8S_SECRET_NAME
  _require_array K8S_SECRET_MAPPINGS
  _fetch_gcp_secret

  _K8S_SECRET_ARGS=()
  for mapping in "${K8S_SECRET_MAPPINGS[@]}"; do
    local env_name="${mapping%%=*}"
    local json_key="${mapping#*=}"
    local value
    value=$(echo "$_GCP_SECRET_DATA" | jq -r ".$json_key")
    _K8S_SECRET_ARGS+=("--from-literal=$env_name=$value")
  done

  _apply_k8s_secret
}

_require_var() {
  for var in "$@"; do
    if [ -z "${!var}" ]; then
      echo "Error: $var is required but not set."
      exit 1
    fi
  done
}

_require_array() {
  local arr_name="$1[@]"
  local arr=("${!arr_name}")
  if [ ${#arr[@]} -eq 0 ]; then
    echo "Error: $1 is required but empty."
    exit 1
  fi
}

_fetch_gcp_secret() {
  echo "Syncing secret from GCP Secret Manager to Kubernetes..."
  echo "  GCP secret: $GCP_SECRET_NAME"
  echo "  K8s secret: $K8S_SECRET_NAME"

  if ! gcloud secrets versions access latest --secret="$GCP_SECRET_NAME" --project="$GCP_PROJECT" > /dev/null 2>&1; then
    echo "Error: Could not fetch secret '$GCP_SECRET_NAME' from GCP Secret Manager."
    echo "Make sure the secret exists and you have access."
    exit 1
  fi

  _GCP_SECRET_DATA=$(gcloud secrets versions access latest --secret="$GCP_SECRET_NAME" --project="$GCP_PROJECT")
}

_apply_k8s_secret() {
  kubectl create secret generic "$K8S_SECRET_NAME" \
    "${_K8S_SECRET_ARGS[@]}" \
    --namespace="$NAMESPACE" \
    --dry-run=client -o yaml | kubectl apply -f -
  echo "Secret synced successfully."
}
