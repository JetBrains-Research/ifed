#!/bin/bash
# Print a deployed SERVICE's derived semver for an env. Services carry no semver in-cluster — the only
# deployed identity is the image tag, a git ref (branch-commit[-dirty-hash]) — so this maps the running tag
# back to its commit and reads the versions/<comp>.json golden AS OF that commit. Read-only, best-effort:
# prints nothing (→ "—" in `./version live`) on any failure; never mutates the cluster; needs no redeploy.
# Usage: script/live-version.sh <workload> <stgn|prod> [golden]
#   <workload>  the k8s deployment/statefulset name to read the running image tag from
#   [golden]    the versions/<golden>.json to read AT that workload's commit (default: <workload>) — for a
#               contract, pass the contract name so each carrier workload reports the contract's version.
set -uo pipefail

comp="${1:-}"; env="${2:-}"; golden="${3:-${1:-}}"
[ -n "$comp" ] && [ -n "$env" ] || exit 0
command -v kubectl >/dev/null 2>&1 || exit 0
command -v gcloud  >/dev/null 2>&1 || exit 0
REPO_ROOT="$(git -C "$(dirname "${BASH_SOURCE[0]}")" rev-parse --show-toplevel 2>/dev/null)" || exit 0

: "${IFED_STGN_CLUSTER_NAME:=ifed-stgn}"
: "${IFED_PROD_CLUSTER_NAME:=ifed-prod}"
: "${IFED_CLUSTER_ZONE:=europe-west4-a}"
: "${IFED_CLUSTER_PROJECT:=jetbrains-fed-compute}"
: "${NAMESPACE:=default}"

case "$env" in
  stgn) cluster="$IFED_STGN_CLUSTER_NAME" ;;
  prod) cluster="$IFED_PROD_CLUSTER_NAME" ;;
  *) exit 0 ;;
esac
ctx="gke_${IFED_CLUSTER_PROJECT}_${IFED_CLUSTER_ZONE}_${cluster}"

# Isolated KUBECONFIG so the operator's default context is untouched; reuse a cached context, else fetch creds.
kc="$(mktemp)"; trap 'rm -f "$kc"' EXIT
[ -f "$HOME/.kube/config" ] && cp "$HOME/.kube/config" "$kc"
export KUBECONFIG="$kc"
if kubectl config get-contexts -o name 2>/dev/null | grep -qx "$ctx"; then
  kubectl config use-context "$ctx" >/dev/null 2>&1 || exit 0
else
  gcloud container clusters get-credentials "$cluster" --zone "$IFED_CLUSTER_ZONE" \
    --project "$IFED_CLUSTER_PROJECT" --quiet >/dev/null 2>&1 || exit 0
fi

# The running image tag (Deployment, or StatefulSet for sharded workloads).
img="$(kubectl get deploy "$comp" -n "$NAMESPACE" -o jsonpath='{.spec.template.spec.containers[0].image}' 2>/dev/null)"
[ -n "$img" ] || img="$(kubectl get statefulset "$comp" -n "$NAMESPACE" -o jsonpath='{.spec.template.spec.containers[0].image}' 2>/dev/null)"
[ -n "$img" ] || exit 0

tag="${img##*:}"       # repo:tag -> tag
tag="${tag%-dirty-*}"  # drop a dirty suffix if present
commit="${tag##*-}"    # commit = trailing git short-hash segment of branch-commit
[ -n "$commit" ] || exit 0

# The blessed semver as of the deployed commit (empty if that golden did not exist yet at that commit).
git -C "$REPO_ROOT" show "${commit}:versions/${golden}.json" 2>/dev/null \
  | python3 -c "import json,sys; print(json.load(sys.stdin).get('version',''))" 2>/dev/null
exit 0
