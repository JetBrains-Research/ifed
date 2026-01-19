#!/bin/sh

(cd "$(dirname "$0")/.." && terraform apply -var-file=stgn/config.tfvars "$@")
