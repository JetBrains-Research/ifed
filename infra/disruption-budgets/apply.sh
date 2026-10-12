#!/usr/bin/env bash
set -euo pipefail

stage="${1:?Usage: apply.sh stgn|prod}"
case "$stage" in
  stgn|prod) ;;
  *) echo "Environment must be stgn or prod" >&2; exit 1 ;;
esac

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
source "$script_dir/../../script/common/gcloud-account.sh"
ensure_gcloud_account

helm upgrade --install ifed-disruption-budgets "$script_dir" \
  --kube-context="gke_${IFED_GCP_PROJECT}_europe-west4-a_ifed-${stage}" \
  --namespace default \
  --atomic --wait --timeout 5m
