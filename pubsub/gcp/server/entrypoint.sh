#!/usr/bin/env bash

gcloud --quiet beta emulators pubsub start \
  --host-port="0.0.0.0:${PORT}" \
  --data-dir=/opt/data \
  --project=test-project 2>&1 \
  | grep --line-buffered -v -e "io.gapi.emulators.netty" -e "INFO: Detected"
