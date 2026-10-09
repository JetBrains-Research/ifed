: "${NAMESPACE:=default}"
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[1]}")" && pwd)"
REPO_ROOT="$(git rev-parse --show-toplevel)"
HELM_DIR="${SCRIPT_DIR}/../helm"
source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/gcloud-account.sh"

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
  if [[ "${IFED_REQUIRE_PREBUILT_IMAGE:-0}" == 1 ]]; then
    require_image
    return
  fi
  local dockerfile="${1:-Dockerfile}"
  if [ "$#" -gt 0 ]; then shift; fi
  echo "Checking if image exists: $IMAGE_URL"
  if ! gcloud container images describe "$IMAGE_URL" >/dev/null 2>&1; then
    echo "Image not found in registry. Building and pushing: $IMAGE_URL"
    cd "$REPO_ROOT" || exit 1
    # Private package indexes authenticate through the build secret.
    local secret_args=()
    [ -f "${HOME}/.netrc" ] && secret_args+=(--secret "id=netrc,src=${HOME}/.netrc")
    bash "$REPO_ROOT/script/common/docker-build.sh" "${dockerfile//\//-}-linux-amd64" --load "${secret_args[@]}" --platform linux/amd64 -t "$IMAGE_URL" -f "$dockerfile" "$@" .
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
: "${IFED_PROD_CLUSTER_NAME:=ifed-prod}"
: "${IFED_CLUSTER_ZONE:=europe-west4-a}"
: "${IFED_CLUSTER_PROJECT:=jetbrains-fed-compute}"

get_cluster_credentials() {
  local cluster_name=$1 output status attempt=1 delay=5
  while true; do
    if output=$(gcloud container clusters get-credentials "$cluster_name" \
         --zone "$IFED_CLUSTER_ZONE" \
         --project "$IFED_CLUSTER_PROJECT" \
         --quiet 2>&1); then
      printf '%s\n' "$output"
      return 0
    else
      status=$?
    fi
    printf '%s\n' "$output" >&2
    if (( attempt >= 5 )) || ! printf '%s\n' "$output" | grep -Eiq \
        'timeout|timed out|connection (reset|aborted|refused)|temporarily unavailable|service unavailable|internal server error|too many requests|HTTP[^[:digit:]]*(429|500|502|503|504)([^[:digit:]]|$)'; then
      return "$status"
    fi
    echo "Credential fetch for '$cluster_name' failed temporarily; retrying in ${delay}s (attempt $attempt/5)." >&2
    sleep "$delay"
    attempt=$((attempt + 1))
    delay=$((delay * 2))
  done
}

# Point kubectl at the cluster matching $IFED_ENV using a per-invocation
# KUBECONFIG tempfile, so the operator's default kubectl context outside this
# script is never altered. Call this once at the top of every
# {stgn,prod}/{upgrade,uninstall}.sh after sourcing this file and setting
# IFED_ENV. The tempfile is deleted on script exit via an EXIT trap.
#
# Note: sourcing scripts must not install their own EXIT trap, as that would
# overwrite the cleanup registered here. Use ERR traps (as the existing scripts
# do) or add explicit `rm -f "$KUBECONFIG"` before setting a custom EXIT trap.

ensure_kube_context() {
  _require_var IFED_ENV
  ensure_gcloud_account
  local cluster_name
  case "$IFED_ENV" in
    stgn) cluster_name="$IFED_STGN_CLUSTER_NAME" ;;
    prod) cluster_name="$IFED_PROD_CLUSTER_NAME" ;;
    *) echo "Error: IFED_ENV='$IFED_ENV' is not 'stgn' or 'prod'" >&2; exit 1 ;;
  esac
  local expected="gke_${IFED_CLUSTER_PROJECT}_${IFED_CLUSTER_ZONE}_${cluster_name}"

  local tmp_kubeconfig
  tmp_kubeconfig=$(mktemp)
  # Seed with the user's existing kubeconfig so any already-cached contexts
  # (including $expected, if previously fetched) are reusable without a re-auth.
  if [ -f "${HOME}/.kube/config" ]; then
    cp "${HOME}/.kube/config" "$tmp_kubeconfig"
  fi
  export KUBECONFIG="$tmp_kubeconfig"
  trap "rm -f '$tmp_kubeconfig'" EXIT

  if kubectl config get-contexts -o name 2>/dev/null | grep -qx "$expected"; then
    echo "Using kubectl context: $expected (isolated KUBECONFIG; your shell is not affected)"
    kubectl config use-context "$expected" >/dev/null
  else
    echo "Fetching credentials for cluster '$cluster_name' (zone $IFED_CLUSTER_ZONE) into isolated KUBECONFIG..."
    get_cluster_credentials "$cluster_name"
  fi
}

# Determine which image tag to promote to prod. Precedence:
#   1. Explicit tag passed as $1 to the script (caller forwards to resolve_promotion_tag).
#   2. The tag currently running in stgn for the deployment named $RELEASE_NAME,
#      discovered via a temporary KUBECONFIG so the active prod kubectl context
#      is not disturbed.
# Sets IMAGE_TAG and IMAGE_URL on success.
resolve_promotion_tag() {
  _require_var RELEASE_NAME
  local override="${1:-}"
  if [ -n "$override" ]; then
    IMAGE_TAG="$override"
    echo "Using override image tag: $IMAGE_TAG"
  else
    echo "Discovering image currently deployed in stgn (cluster: $IFED_STGN_CLUSTER_NAME)..."
    local tmp_kubeconfig
    tmp_kubeconfig=$(mktemp)
    if ! KUBECONFIG="$tmp_kubeconfig" get_cluster_credentials "$IFED_STGN_CLUSTER_NAME"; then
      rm -f "$tmp_kubeconfig"
      echo "Error: failed to get credentials for stgn cluster '$IFED_STGN_CLUSTER_NAME'." >&2
      exit 1
    fi
    local stgn_image
    # Service may be a Deployment or (sharded hive) a StatefulSet.
    stgn_image=$(KUBECONFIG="$tmp_kubeconfig" kubectl get deploy "$RELEASE_NAME" \
      -n "$NAMESPACE" \
      -o jsonpath='{.spec.template.spec.containers[0].image}' 2>/dev/null || true)
    if [ -z "$stgn_image" ]; then
      stgn_image=$(KUBECONFIG="$tmp_kubeconfig" kubectl get statefulset "$RELEASE_NAME" \
        -n "$NAMESPACE" \
        -o jsonpath='{.spec.template.spec.containers[0].image}' 2>/dev/null || true)
    fi
    if [ -z "$stgn_image" ]; then
      echo "Error: workload '$RELEASE_NAME' (deployment/statefulset) not found in stgn namespace '$NAMESPACE'." >&2
      echo "Workloads currently in stgn/$NAMESPACE:" >&2
      KUBECONFIG="$tmp_kubeconfig" kubectl get deploy,statefulset -n "$NAMESPACE" -o name >&2 || true
      echo "" >&2
      echo "Either deploy '$RELEASE_NAME' to stgn first, or pass an explicit tag:" >&2
      echo "  ./<service>/prod/upgrade.sh <image-tag>" >&2
      rm -f "$tmp_kubeconfig"
      exit 1
    fi
    rm -f "$tmp_kubeconfig"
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

# Guardrail for prod deploys. Prod never builds images locally — it promotes a
# tag already in the registry (see resolve_promotion_tag/require_image) — so the
# only thing we need to verify is that the operator is actually pointed at prod.
# Bypass for emergencies only: IFED_PROD_SKIP_PREFLIGHT=1
prod_preflight() {
  if [ "${IFED_PROD_SKIP_PREFLIGHT:-0}" = "1" ]; then
    echo "WARNING: prod preflight skipped (IFED_PROD_SKIP_PREFLIGHT=1)." >&2
    return 0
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

  echo "prod preflight OK: kubectl context=$ctx"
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
  kubectl logs -n "$NAMESPACE" -l "$log_selector" --all-containers=true --prefix=true --ignore-errors=true --tail=50 2>/dev/null || echo "No logs available"
  echo ""
  echo "Previous container logs:"
  kubectl logs -n "$NAMESPACE" -l "$log_selector" --all-containers=true --prefix=true --ignore-errors=true --previous --tail=50 2>/dev/null || echo "No previous logs available"
  echo ""
  echo "Pod descriptions:"
  kubectl describe pods -n "$NAMESPACE" -l "$log_selector"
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

  if ! gcloud secrets versions access latest --secret="$GCP_SECRET_NAME" --project="$IFED_GCP_PROJECT" > /dev/null 2>&1; then
    echo "Error: Could not fetch secret '$GCP_SECRET_NAME' from project '$IFED_GCP_PROJECT'."
    echo "Make sure the secret exists there and you have access."
    exit 1
  fi

  _GCP_SECRET_DATA=$(gcloud secrets versions access latest --secret="$GCP_SECRET_NAME" --project="$IFED_GCP_PROJECT")
}

_apply_k8s_secret() {
  kubectl create secret generic "$K8S_SECRET_NAME" \
    "${_K8S_SECRET_ARGS[@]}" \
    --namespace="$NAMESPACE" \
    --dry-run=client -o yaml | kubectl apply -f -
  echo "Secret synced successfully."
}
