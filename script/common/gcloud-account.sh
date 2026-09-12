#!/bin/bash
# The registry, clusters and deps buckets live in a JetBrains project, so act as a JetBrains
# identity even when the shell is logged in as something else. Scoped to this process tree via
# CLOUDSDK_CORE_ACCOUNT, the same isolation ensure_kube_context uses for KUBECONFIG: the
# caller's `gcloud config` is left as they set it.

: "${IFED_GCP_PROJECT:=jetbrains-fed-compute}"

ensure_gcloud_account() {
  [ -n "${CLOUDSDK_CORE_ACCOUNT:-}" ] && return 0
  local account="${IFED_GCP_ACCOUNT:-}"
  if [ -z "$account" ]; then
    account=$(gcloud auth list --format="value(account)" 2>/dev/null | grep -m1 '@jetbrains\.com$' || true)
  fi
  if [ -z "$account" ]; then
    echo "Error: no @jetbrains.com account is credentialed, so pushes to $IFED_GCP_PROJECT will be" >&2
    echo "denied. Run 'gcloud auth login <you>@jetbrains.com', or set IFED_GCP_ACCOUNT." >&2
    exit 1
  fi
  export CLOUDSDK_CORE_ACCOUNT="$account"
  echo "Using gcloud account: $account (this process only; your gcloud config is unchanged)"
}
