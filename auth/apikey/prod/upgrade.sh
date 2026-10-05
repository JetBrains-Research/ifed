#!/bin/bash
set -eo pipefail

source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/../../../script/common/upgrade.sh"
export IFED_ENV=prod
ensure_kube_context
prod_preflight
RELEASE_NAME=oauth-apikey
POD_SELECTOR="app=oauth-apikey"

GCP_SECRET_NAME="ifed-prod-session-signing-key"
K8S_SECRET_NAME="oauth-apikey-session"
K8S_SECRET_KEY="IFED_SESSION_SIGNING_KEY"
sync_gcp_secret

resolve_promotion_tag "$1"
require_image
trap 'show_debug_info' ERR
helm_deploy
show_success
