#!/bin/sh
# Publish only what the index lacks: an already-deployed version is neither rebuilt nor uploaded.
set -eu

cd "$(dirname "$0")"

INDEX="https://packages.jetbrains.team/pypi/p/fed/python/simple"

force=0
dry_run=0
for arg in "$@"; do
  case "$arg" in
    --force) force=1 ;;
    --dry-run) dry_run=1 ;;
    *) echo "Usage: ./deploy.sh [--force] [--dry-run]" >&2; exit 1 ;;
  esac
done

if [ "$force" -eq 1 ]; then
  exec make publish
fi

sdk_version=$(cat VERSION)
pyproject_version() { sed -n 's/^version = "\([^"]*\)".*/\1/p' "$1" | head -1; }
server_abi_version=$(pyproject_version abi/server/pyproject.toml)
agent_abi_version=$(pyproject_version abi/agent/pyproject.toml)

# The host wheel's platform tag comes from the build python, so match its prefix, not the whole tag.
case "$(uname -s)" in
  Darwin) host_tag=macosx ;;
  Linux) case "$(uname -m)" in
           x86_64 | amd64) host_tag=linux_x86_64 ;;
           *) host_tag="linux_$(uname -m)" ;;
         esac ;;
  *) echo "No native wheel is built for $(uname -s)." >&2; exit 1 ;;
esac

listing=$(mktemp)
trap 'rm -f "$listing"' EXIT

deployed() {  # package name, file name prefix -> 0 when the index already carries it
  code=$(curl -sS -o "$listing" -w '%{http_code}' "$INDEX/$1/") || code=000
  case "$code" in
    200) grep -qF "$2" "$listing" ;;
    404) return 1 ;;  # nothing of this package is published yet
    *) echo "Cannot read $INDEX/$1/ (HTTP $code), so what is deployed is unknown." >&2
       echo "Fix the index access, or run ./deploy.sh --force to build and publish everything." >&2
       exit 1 ;;
  esac
}

needed=""
deployed ifed-sdk "ifed_sdk-$sdk_version-py3-none-any.whl" ||
  needed="$needed pure"
deployed ifed-server-abi "ifed_server_abi-$server_abi_version-py3-none-any.whl" ||
  needed="$needed pure"
deployed ifed-agent-abi "ifed_agent_abi-$agent_abi_version-py3-none-$host_tag" ||
  needed="$needed host"
deployed ifed-agent-abi "ifed_agent_abi-$agent_abi_version-py3-none-linux_x86_64" ||
  needed="$needed linux"
deployed ifed-agent-abi "ifed_agent_abi-$agent_abi_version-py3-none-linux_aarch64" ||
  needed="$needed linux"

targets=""
case "$needed" in *pure*) targets="$targets wheels-pure" ;; esac
case "$needed" in *host*) targets="$targets wheel-native-host" ;; esac
case "$needed" in *linux*) targets="$targets wheels-native-linux" ;; esac

if [ -z "$targets" ]; then
  echo "Nothing to publish: ifed-sdk $sdk_version, ifed-server-abi $server_abi_version and"
  echo "ifed-agent-abi $agent_abi_version are all on the index already."
  exit 0
fi

echo "To build:$targets"
if [ "$dry_run" -eq 1 ]; then
  echo "(--dry-run: nothing built, nothing published)"
  exit 0
fi

make clean-dist
# A target builds every package it owns, so dist can hold a version that is already up there.
# shellcheck disable=SC2086
make $targets
make publish-dist
