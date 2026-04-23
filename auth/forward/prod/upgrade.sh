#!/bin/bash
set -e

source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/../../../script/common/upgrade.sh"
export IFED_ENV=prod
ensure_kube_context
prod_preflight
RELEASE_NAME=oauth-forward
POD_SELECTOR="app=oauth-forward"

GCP_SECRET_NAME=ifed-prod-oauth-credentials
K8S_SECRET_NAME=oauth-forward-credentials
K8S_SECRET_MAPPINGS=(
  "SECRET=cookie_secret"
  "PROVIDERS_GOOGLE_CLIENT_ID=client_id"
  "PROVIDERS_GOOGLE_CLIENT_SECRET=client_secret"
  "DOMAIN=allowed_email_domain"
)
sync_gcp_secret_json

resolve_promotion_tag "$1"
require_image
trap 'show_debug_info' ERR
helm_deploy
show_success
