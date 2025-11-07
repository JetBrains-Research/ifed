#!/bin/bash

/etc/temporal/entrypoint.sh autosetup 2>&1 | grep -v "INFO" | grep -v "DEBUG" &

echo "Waiting for Temporal to be ready..."
until wget -q --spider "http://localhost:$FRONTEND_HTTP_PORT/api/v1/namespaces/default" 2>/dev/null; do
  echo "Temporal not ready yet, retrying in 1s..."
  sleep 1
done
echo "Temporal is ready!"

set -euo pipefail
temporal operator search-attribute create --namespace default --name Population --type Keyword
temporal operator search-attribute create --namespace default --name Assignable --type Bool

echo "Search attributes are registered"
echo "Ready to serve!"
wait