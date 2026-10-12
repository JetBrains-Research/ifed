#!/usr/bin/env bash
set -euo pipefail

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
config="$script_dir/.private/config.docker.env"
umask 077
mkdir -p "$(dirname "$config")"
touch "$config"
chmod 600 "$config"

if grep -q '^SECRET=' "$config"; then
  exit 0
fi

printf '\nSECRET=%s\n' "$(openssl rand -hex 16)" >> "$config"
echo "Generated a local auth-forward session secret in $config"
