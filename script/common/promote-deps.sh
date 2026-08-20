#!/bin/bash
# Promote PyTorch native deps from the staging GCS bucket to the prod bucket.
# Single source of the stgn->prod bucket pair, shared by tool/deploy.sh (stable
# channel) and agent/hive/prod/upgrade.sh. Additive rsync (no -d) — never deletes
# prod-only artifacts.

: "${IFED_STGN_DEPS_BUCKET:=ifed-stgn-deps}"
: "${IFED_PROD_DEPS_BUCKET:=ifed-prod-deps}"

source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/gcloud-account.sh"

promote_deps() {
  ensure_gcloud_account
  local src="gs://${IFED_STGN_DEPS_BUCKET}/"
  local dst="gs://${IFED_PROD_DEPS_BUCKET}/"
  echo "Promoting pytorch native deps: $src -> $dst ..."
  gsutil -m rsync -r "$src" "$dst"
}

# Run when executed directly; expose promote_deps to the caller when sourced.
if [[ "${BASH_SOURCE[0]}" == "${0}" ]]; then
  set -euo pipefail
  promote_deps
fi
