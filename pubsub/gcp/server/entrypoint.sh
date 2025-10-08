#!/usr/bin/env bash

gcloud --quiet beta emulators pubsub start \
  --host-port="0.0.0.0:${PORT}" \
  --data-dir=/opt/data \
  --project=test-project
