#!/bin/bash
set -e

source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/../../../script/common/upgrade.sh"
export IFED_ENV=stgn
ensure_kube_context
REPO_ROOT="$(cd "$SCRIPT_DIR/../../.." && pwd)"
RELEASE_NAME=agent-hive
POD_SELECTOR="app=agent-hive"
generate_image_tag "$1"
trap 'show_debug_info' ERR
export IFED_DEPS_GCS_BUCKET=ifed-stgn-deps
if [[ "${IFED_SKIP_DEPS:-0}" != 1 ]]; then
  "$REPO_ROOT/engine/pytorch/agent/deploy.sh" linux-x86_64
fi
build_hive_image() (
  "$REPO_ROOT/gradlew" -p "$REPO_ROOT" :engine:pytorch:agent:computeBridgeVersion --no-configuration-cache
  bridge_context=$(mktemp -d)
  trap 'rm -rf "$bridge_context"' EXIT
  bash "$REPO_ROOT/script/native/prepare-hive-bridge.sh" "$bridge_context"
  ensure_image "agent/hive/Dockerfile" --build-arg IFED_BRIDGE=published \
    --build-context "hivebridge=$bridge_context" \
    --build-arg "IFED_CMAKE_JOBS=${IFED_CMAKE_JOBS:-1}"
)
if [[ "${IFED_REQUIRE_PREBUILT_IMAGE:-0}" == 1 ]]; then
  require_image
elif ! gcloud container images describe "$IMAGE_URL" >/dev/null 2>&1; then
  build_hive_image
fi
helm_deploy
# OnDelete strategy: helm changes the spec but won't restart pods, so force an all-at-once parallel restart.
echo "Restarting $RELEASE_NAME pods to apply the new spec..."
REPLICAS=$(kubectl get statefulset "$RELEASE_NAME" -n "$NAMESPACE" -o jsonpath='{.spec.replicas}')
kubectl delete pod -l "$POD_SELECTOR" -n "$NAMESPACE"
# Poll the StatefulSet status by GET, not `kubectl wait`: --for=condition=Ready latches onto the
# terminating same-name old pods, and --for=jsonpath fails to re-evaluate the status transition via
# watch (hangs even after it's satisfied). Gate on all replicas updated+ready; OnDelete leaves
# currentRevision stale so revision-equality is never reached and must not be checked.
echo "Waiting for $RELEASE_NAME: $REPLICAS pods updated to the new revision and ready..."
deadline=$(( $(date +%s) + 600 ))
while :; do
  status=$(kubectl get statefulset "$RELEASE_NAME" -n "$NAMESPACE" -o jsonpath='{.status.readyReplicas}/{.status.updatedReplicas}' 2>/dev/null)
  [ "$status" = "$REPLICAS/$REPLICAS" ] && { echo "Rollout complete (ready/updated=$status)."; break; }
  if [ "$(date +%s)" -ge "$deadline" ]; then echo "Timed out waiting for $RELEASE_NAME rollout (last ready/updated=${status:-none})" >&2; exit 1; fi
  sleep 5
done
show_success
