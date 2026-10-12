#!/usr/bin/env bash
set -euo pipefail

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cert_dir="${1:-$script_dir/certs}"
required=(ca.cert ca.key cluster.pem cluster.key client.pem client.key)

complete=true
present=false
for name in "${required[@]}"; do
  [[ -f "$cert_dir/$name" ]] || complete=false
  [[ -e "$cert_dir/$name" ]] && present=true
done

if "$complete"; then
  openssl verify -CAfile "$cert_dir/ca.cert" "$cert_dir/cluster.pem" "$cert_dir/client.pem"
  exit 0
fi

if "$present"; then
  echo "Incomplete certificate set in $cert_dir; move it aside before generating a new set." >&2
  exit 1
fi

umask 077
mkdir -p "$cert_dir"
temp_dir="$(mktemp -d "$cert_dir/.generating.XXXXXX")"
trap 'rm -rf "$temp_dir"' EXIT

openssl genrsa -out "$temp_dir/ca.key" 4096
openssl req -x509 -new -key "$temp_dir/ca.key" -sha256 -days 3650 \
  -out "$temp_dir/ca.cert" -subj '/O=IFED Local Development/CN=IFED local CA'

for identity in cluster client; do
  openssl req -new -newkey rsa:4096 -nodes \
    -keyout "$temp_dir/$identity.key" -out "$temp_dir/$identity.csr" \
    -config "$script_dir/$identity-cert.conf"
  openssl x509 -req -in "$temp_dir/$identity.csr" \
    -CA "$temp_dir/ca.cert" -CAkey "$temp_dir/ca.key" -CAcreateserial \
    -out "$temp_dir/$identity.pem" -days 825 -sha256 \
    -extfile "$script_dir/$identity-cert.conf" -extensions req_ext
done

openssl verify -CAfile "$temp_dir/ca.cert" "$temp_dir/cluster.pem" "$temp_dir/client.pem"
for name in "${required[@]}"; do
  mv "$temp_dir/$name" "$cert_dir/$name"
done
echo "Generated local Temporal certificates in $cert_dir"
