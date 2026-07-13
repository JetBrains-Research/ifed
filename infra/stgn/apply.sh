#!/bin/sh

# self-init the stgn backend first, so a prior prod init can't leave apply pointed at the wrong state
DIR="$(dirname "$0")"
sh "$DIR/init.sh" && (cd "$DIR/.." && terraform apply -var-file=stgn/config.tfvars "$@")
