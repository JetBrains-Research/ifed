#!/bin/bash
set -e

source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/../../../script/common/upgrade.sh"
export IFED_ENV=stgn
ensure_kube_context
RELEASE_NAME=oauth-agent
helm_uninstall
