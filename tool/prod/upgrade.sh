#!/bin/bash
set -euo pipefail

cd "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/../.."
# The version stgn published in this run, left here by its build or staged by CD: a promotion
# never reads the channel pointer, which by then may name something this run did not verify.
version=$(cat tool/build/dist/version.txt) || {
  echo "$0: no tool/build/dist/version.txt — publish to stgn first" >&2
  exit 1
}
exec ./tool/deploy.sh stable --no-deps --version "$version"
