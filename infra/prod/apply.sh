#!/bin/sh

(cd "$(dirname "$0")/.." && terraform apply -var-file=prod/config.tfvars "$@")
