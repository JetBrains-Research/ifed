#!/usr/bin/env bash

set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

"$root/gradlew" :tool:shadowJar --console=plain

jars=("$root"/tool/build/libs/tool-*-all.jar)
if [[ ! -f "${jars[0]}" ]]; then
  echo "IFED tool JAR was not produced" >&2
  exit 1
fi

exec java -jar "${jars[0]}" "$@"