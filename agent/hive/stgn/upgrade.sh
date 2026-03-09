#!/bin/bash
set -e

source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/../../../script/common/upgrade.sh"
REPO_ROOT="$(cd "$SCRIPT_DIR/../../.." && pwd)"
RELEASE_NAME=agent-hive
POD_SELECTOR="app=agent-hive"
generate_image_tag "$1"
trap 'show_debug_info' ERR
"$REPO_ROOT/engine/pytorch/agent/deploy.sh" linux-x86_64
ensure_image "agent/hive/Dockerfile"
helm_deploy
show_success
