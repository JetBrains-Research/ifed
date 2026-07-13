#!/bin/bash
# Print the latest published version of an ifed python library from the JetBrains Space PyPI simple index.
# Best-effort: prints nothing (→ "—" in `./version live`) on error. Override the index via IFED_PYPI_SIMPLE_URL.
# Usage: script/pypi-version.sh <package-name>
set -uo pipefail

pkg="${1:-}"; [ -n "$pkg" ] || exit 0
command -v curl >/dev/null 2>&1 || exit 0
: "${IFED_PYPI_SIMPLE_URL:=https://packages.jetbrains.team/pypi/p/fed/python/simple}"
norm="$(echo "$pkg" | tr 'A-Z_' 'a-z-')"   # PEP 503 name normalization for the index path

auth=()
[ -n "${UV_PUBLISH_USERNAME:-}" ] && [ -n "${UV_PUBLISH_PASSWORD:-}" ] && auth=(-u "${UV_PUBLISH_USERNAME}:${UV_PUBLISH_PASSWORD}")

# Scrape version strings out of the distribution filenames on the simple-index page (filenames may use
# either '-' or '_' between name and version), then pick the highest.
curl -fsSL --connect-timeout 5 --max-time 10 "${auth[@]}" "${IFED_PYPI_SIMPLE_URL}/${norm}/" 2>/dev/null \
  | grep -oE "${norm//-/[-_]}-[0-9]+\.[0-9]+\.[0-9]+" \
  | sed -E 's/.*-([0-9]+\.[0-9]+\.[0-9]+)$/\1/' \
  | sort -V | tail -1
exit 0
