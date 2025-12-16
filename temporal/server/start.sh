#!/bin/bash

/etc/temporal/entrypoint.sh autosetup 2>&1 | grep -v "INFO" | grep -v "DEBUG" &

echo "Waiting for Temporal to be ready..."
until wget -q --spider "http://localhost:$FRONTEND_HTTP_PORT/api/v1/namespaces/default" 2>/dev/null; do
  echo "Temporal not ready yet, retrying in 1s..."
  sleep 1
done
echo "Temporal is ready!"

retry() {
  local max_retries=5
  local retry_delay=2
  local command=("$@")
  for i in $(seq 1 $max_retries); do
    if "${command[@]}"; then
      return 0
    else
      if [ "$i" -lt $max_retries ]; then
        echo "Command failed (attempt $i/$max_retries), retrying in ${retry_delay}s..."
        sleep $retry_delay
      else
        echo "Command failed after $max_retries attempts"
        return 1
      fi
    fi
  done
}

# Register search attributes (Temporal server internally uses plaintext, TLS is handled by nginx proxy)
echo "Registering search attributes..."
retry temporal operator search-attribute create --namespace default --name Population --type Keyword \
  --address localhost:8000
retry temporal operator search-attribute create --namespace default --name Assignable --type Bool \
  --address localhost:8000

echo "Search attributes are registered"
echo "Ready to serve!"
touch /tmp/temporal-ready
wait
