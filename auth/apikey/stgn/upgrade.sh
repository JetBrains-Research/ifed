#!/bin/bash
set -e

source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/../../../script/common/upgrade.sh"
export IFED_ENV=stgn
ensure_kube_context
RELEASE_NAME=oauth-apikey
POD_SELECTOR="app=oauth-apikey"

# Sync the ifed session-token signing key from GCP Secret Manager into the k8s Secret the deployment
# references (sessionSigningSecret in values.yaml). Skipped (with a warning) if the GCP secret does not
# exist yet — the service still starts, but the session exchange stays disabled (/session/* → 503).
GCP_SECRET_NAME="ifed-stgn-session-signing-key"
K8S_SECRET_NAME="oauth-apikey-session"
K8S_SECRET_KEY="IFED_SESSION_SIGNING_KEY"
if gcloud secrets describe "$GCP_SECRET_NAME" --project="$IFED_GCP_PROJECT" >/dev/null 2>&1; then
  sync_gcp_secret
else
  echo "WARNING: GCP secret '$GCP_SECRET_NAME' not found; session exchange will be DISABLED until it is created and this service is redeployed."
fi

generate_image_tag "$1"
ensure_image "auth/apikey/Dockerfile"
trap 'show_debug_info' ERR
helm_deploy
show_success
