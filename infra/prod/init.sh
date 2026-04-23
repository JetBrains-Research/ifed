#!/bin/sh

(cd "$(dirname "$0")/.." && terraform init -backend-config=prod/backend.tfvars -reconfigure "$@")
