#!/bin/bash
set -euo pipefail

repo_root=$(cd "$(dirname "$0")/../.." && pwd)
output=$1
version=$(cat "$repo_root/engine/pytorch/agent/build/generated-resources/bridge-version.txt")
[[ "$version" =~ ^[0-9a-f]{8}$ ]] || { echo 'Invalid bridge version' >&2; exit 1; }
base_url=${IFED_DEPS_BASE_URL:-https://packages.jetbrains.team/files/p/fed/fedor/ifed}
uri="${base_url%/}/deps/pytorch-agent-bridge/$version/linux-x86_64-cpu.tar.gz"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

if [[ -f "${IFED_CANDIDATE_BRIDGES:-}/linux-x86_64-cpu.tar.gz" ]]; then
  [[ "$(cat "$IFED_CANDIDATE_BRIDGES/bridge-version.txt")" == "$version" ]] || { echo 'Candidate bridge version mismatch' >&2; exit 1; }
  cp "$IFED_CANDIDATE_BRIDGES/linux-x86_64-cpu.tar.gz" "$work/bridge.tar.gz"
  cp "$IFED_CANDIDATE_BRIDGES/linux-x86_64-cpu.tar.gz.sha256" "$work/bridge.sha256"
else
  curl -fsSL --retry 3 --retry-all-errors --connect-timeout 15 "$uri" -o "$work/bridge.tar.gz"
  curl -fsSL --retry 3 --retry-all-errors --connect-timeout 15 "$uri.sha256" -o "$work/bridge.sha256"
fi
python3 "$repo_root/script/native/hive-bridge.py" unpack "$work/bridge.tar.gz" "$work/bridge.sha256" "$work/native"
abi_version=$(python3 -c 'import sys,tomllib; print(tomllib.load(open(sys.argv[1], "rb"))["project"]["version"])' \
  "$repo_root/engine/pytorch/python/abi/agent/pyproject.toml")
find_links=()
[[ -n "${IFED_CANDIDATE_WHEELS:-}" ]] && find_links=(--find-links "$IFED_CANDIDATE_WHEELS")
uv pip install "${find_links[@]}" --no-deps --only-binary :all: --target "$work/abi" \
  --python-version 3.13 --python-platform x86_64-manylinux_2_28 \
  --default-index https://packages.jetbrains.team/pypi/p/fed/python/simple/ \
  "ifed-agent-abi==$abi_version"
cp "$work/abi/ifed_agent_abi/_native/libpytorch_agent_bridge_play-linux-x86_64.so" "$work/native/"
mkdir -p "$output"
tar -czf "$output/bridge.tar.gz" -C "$work/native" .
shasum -a 256 "$output/bridge.tar.gz" | awk '{print $1}' > "$output/bridge.sha256"
printf '%s\n' "$version" > "$output/bridge-version.txt"
