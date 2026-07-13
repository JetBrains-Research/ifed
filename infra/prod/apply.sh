#!/bin/sh

# self-init the prod backend first, so a prior stgn init can't leave apply pointed at the wrong state
DIR="$(dirname "$0")"
sh "$DIR/init.sh" && (cd "$DIR/.." && terraform apply -var-file=prod/config.tfvars "$@")
