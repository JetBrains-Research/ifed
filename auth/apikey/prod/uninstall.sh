#!/bin/bash
set -e

source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/../../../script/common/upgrade.sh"
export IFED_ENV=prod
ensure_kube_context
prod_preflight
RELEASE_NAME=oauth-apikey
helm_uninstall
