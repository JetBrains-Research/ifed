#!/bin/bash
set -e

source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/../../../script/common/upgrade.sh"
export IFED_ENV=stgn
ensure_kube_context
RELEASE_NAME=oauth-forward
POD_SELECTOR="app=oauth-forward"

GCP_SECRET_NAME=ifed-stgn-oauth-credentials
K8S_SECRET_NAME=oauth-forward-credentials
K8S_SECRET_MAPPINGS=(
  "SECRET=cookie_secret"
  "PROVIDERS_GOOGLE_CLIENT_ID=client_id"
  "PROVIDERS_GOOGLE_CLIENT_SECRET=client_secret"
  "DOMAIN=allowed_email_domain"
)
sync_gcp_secret_json

generate_image_tag "$1"
ensure_image "auth/forward/Dockerfile"
trap 'show_debug_info' ERR
helm_deploy
show_success
