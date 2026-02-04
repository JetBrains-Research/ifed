#!/bin/bash

/etc/temporal/entrypoint.sh autosetup 2>&1 | grep -v "INFO" | grep -v "DEBUG" &

TLS_OPTS="--tls --tls-cert-path /etc/temporal/certs/client.pem --tls-key-path /etc/temporal/certs/client.key --tls-ca-path /etc/temporal/certs/ca.cert --tls-disable-host-verification"
CURL_TLS="--cacert /etc/temporal/certs/ca.cert --cert /etc/temporal/certs/client.pem --key /etc/temporal/certs/client.key -k"

echo "Waiting for Temporal HTTP API (port 8001)..."
until curl -sf $CURL_TLS https://localhost:8001/api/v1/system-info >/dev/null 2>&1; do
  sleep 1
done
echo "Temporal HTTP API is ready!"

retry() {
  until "$@"; do
    sleep 1
  done
}

echo "Registering search attributes..."
retry temporal operator search-attribute create --address localhost:8000 $TLS_OPTS -n default --name Population --type Keyword
retry temporal operator search-attribute create --address localhost:8000 $TLS_OPTS -n default --name Assignable --type Bool
echo "Search attributes registered"

echo "Ready to serve!"
touch /tmp/temporal-ready
wait
