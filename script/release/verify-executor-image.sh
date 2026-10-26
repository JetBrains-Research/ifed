#!/usr/bin/env bash
set -euo pipefail

image=$1
work_dir=$(mktemp -d)
container=
cleanup() {
  if [[ -n "$container" ]]; then docker rm "$container" >/dev/null; fi
  rm -rf "$work_dir"
}
trap cleanup EXIT

docker run --rm --entrypoint sh "$image" -c '
  test -s /app/LICENSE
  test -s /app/THIRD_PARTY_NOTICES.txt
  test -s /app/licenses/executor-license-inventory.json
  test -s /app/licenses/executor-embedded-notices.txt
  test -s /app/licenses/executor-python-inventory.json
  test -s /app/licenses/executor-uv.lock
  test -s /app/licenses/SOURCES.txt
  test -s /app/licenses/musl-COPYRIGHT.txt
  test -s /app/licenses/python-build-standalone/LICENSE.openssl-3.txt
  test -s /app/licenses/python-build-standalone/LICENSE.sqlite.txt
  test -s /app/licenses/python-build-standalone/LICENSE.tcl.txt
  test -s /usr/share/doc/tini/copyright
  test -s /usr/share/doc/iproute2/copyright
  test -s /usr/share/doc/util-linux/copyright
  test -d /opt/java/openjdk/legal
  test -x /opt/pytorch-venv/bin/python
  test -x /opt/python/cpython-3.13.14-linux-x86_64-gnu/bin/python3.13
  test -s /opt/python/cpython-3.13.14-linux-x86_64-gnu/lib/python3.13/LICENSE.txt
  test "$(cat /opt/python/cpython-3.13.14-linux-x86_64-gnu/BUILD)" = 20260718
  test ! -e /bin/uv
  test ! -e /bin/uvx
'

docker run --rm -i --entrypoint /opt/pytorch-venv/bin/python "$image" \
  - /app/licenses/executor-python-inventory.json \
  < script/release/check_executor_python_inventory.py

container=$(docker create "$image")
docker cp "$container:/app" "$work_dir/app"
java script/release/ScanHostedMarkers.java "$work_dir/app/app.jar"
jar tf "$work_dir/app/app.jar" > "$work_dir/jar-contents.txt"
grep -Eq '(^|/)libpytorch_bridge-linux-x86_64\.so$' "$work_dir/jar-contents.txt"
grep -Eq '(^|/)seccomp-exec-x86_64$' "$work_dir/jar-contents.txt"
grep -Eq '(^|/)libseccomp_lock-x86_64\.so$' "$work_dir/jar-contents.txt"
if grep -aREq 'ifed\.jbf\.app|packages\.jetbrains\.team' \
  "$work_dir/app/LICENSE" "$work_dir/app/THIRD_PARTY_NOTICES.txt" "$work_dir/app/licenses"; then
  echo 'Hosted marker in executor legal files' >&2
  exit 1
fi
