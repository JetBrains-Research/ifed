#!/bin/bash

/etc/temporal/entrypoint.sh autosetup 2>&1 | grep -v "INFO" | grep -v "DEBUG" &

TLS_OPTS="--tls --tls-cert-path /etc/temporal/certs/client.pem --tls-key-path /etc/temporal/certs/client.key --tls-ca-path /etc/temporal/certs/ca.cert --tls-disable-host-verification"

echo "Waiting for Temporal to be ready..."
until temporal operator cluster describe --address localhost:8000 $TLS_OPTS 2>/dev/null; do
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

echo "Creating default namespace..."
retry temporal operator namespace create --address localhost:8000 $TLS_OPTS default || echo "Namespace may already exist"

echo "Registering search attributes..."
retry temporal operator search-attribute create --address localhost:8000 $TLS_OPTS -n default --name Population --type Keyword
retry temporal operator search-attribute create --address localhost:8000 $TLS_OPTS -n default --name Assignable --type Bool

echo "Search attributes are registered"
echo "Ready to serve!"
touch /tmp/temporal-ready
wait
