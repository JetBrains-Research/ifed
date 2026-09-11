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
