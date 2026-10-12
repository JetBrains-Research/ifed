#!/usr/bin/env bash
set -euo pipefail

source_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
overlay_root="${1:-${IFED_DEPLOY_OVERLAY_DIR:-$source_root/.ifed-private}}"

if [[ ! -d "$overlay_root/overlay" ]]; then
  echo "Deployment overlay not found: $overlay_root/overlay" >&2
  exit 1
fi

cp -R "$overlay_root/overlay/." "$source_root/"
echo "Materialized deployment overlay from $overlay_root"
