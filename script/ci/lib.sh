#!/usr/bin/env bash
#
# Helpers shared by the CI gates and their tests. Source it; it defines only functions.
#
# Usage:
#   SCRIPT_DIR=$(cd "$(dirname "$0")" && pwd)
#   . "$SCRIPT_DIR/lib.sh"

die() { echo "${0##*/}: $*" >&2; exit 1; }

read_version() {
  local format=$1
  case "$format" in
    plain) tr -d '[:space:]' ;;
    # By path, not by first match: a `version` under any other table is not the project's.
    pyproject)
      python3 -c '
import sys, tomllib
try:
    print(tomllib.load(sys.stdin.buffer)["project"]["version"])
except tomllib.TOMLDecodeError as e:
    sys.exit(f"not valid TOML: {e}")
except (KeyError, TypeError):
    sys.exit("no project.version")
'
      ;;
    *) die "unknown versionFormat: $format" ;;
  esac
}

version_gt() {
  [[ "$1" != "$2" && "$(printf '%s\n%s\n' "$1" "$2" | sort -V | tail -1)" == "$1" ]]
}

check_unpublished() {
  local name=$1 version=$2 template=$3 status
  local url="${template//\{version\}/$version}"
  if ! status=$(curl --silent --show-error --head --location --connect-timeout 10 --max-time 20 \
    --retry 2 --retry-max-time 30 --output /dev/null --write-out '%{http_code}' "$url"); then
    echo "Cannot verify whether $name $version is published: registry request failed." >&2
    return 1
  fi
  case "$status" in
    404) return 0 ;;
    200)
      echo "$name $version is already published at $url; bump the version again." >&2
      return 1 ;;
    *)
      echo "Cannot verify whether $name $version is published: registry returned HTTP $status." >&2
      return 1 ;;
  esac
}
