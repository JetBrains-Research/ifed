#!/bin/sh

(cd "$(dirname "$0")/.." && terraform init -backend-config=stgn/backend.tfvars -reconfigure "$@")
