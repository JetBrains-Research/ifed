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

test "$(docker image inspect --format '{{.Architecture}}' "$image")" = amd64
docker run --rm --entrypoint sh "$image" -c '
  test -s /app/LICENSE
  test -s /app/THIRD_PARTY_NOTICES.txt
  test -s /app/licenses/agent-hive-license-inventory.json
  test -s /app/licenses/agent-hive-embedded-notices.txt
  test -s /app/licenses/SOURCES.txt
  test -s /app/licenses/CDDL-1.0.txt
  test -s /app/licenses/CDDL-1.1.txt
  test -s /app/licenses/EPL-1.0.txt
  test -s /app/licenses/jna-libffi-LICENSE.txt
  test -s /app/licenses/asm-LICENSE.txt
  test -s /app/licenses/bouncycastle-LICENSE.txt
  test -s /app/licenses/zstd-jni-LICENSE.txt
  test -s /app/licenses/zstd-LICENSE.txt
  test -s /app/licenses/snappy-COPYING.txt
  test -s /app/licenses/oshi-LICENSE.txt
  test -s /app/licenses/jsch-LICENSE.txt
  test -s /app/licenses/jline-LICENSE.txt
  test -s /app/licenses/jnr-x86asm-LICENSE.txt
  test -s /app/licenses/slf4j-reload4j-LICENSE.txt
  test -s /app/licenses/netty-4.1.100-NOTICE.txt
  test -s /app/licenses/netty-NOTICE.txt
  test -s /app/licenses/musl-COPYRIGHT.txt
  test -s /usr/share/doc/tini/copyright
  test -s /usr/share/doc/iproute2/copyright
  test -s /usr/share/doc/util-linux/copyright
  test -d /opt/java/openjdk/legal
  test ! -e /bin/uv
  test ! -e /bin/uvx
'

container=$(docker create "$image")
docker cp "$container:/app" "$work_dir/app"
java script/release/ScanHostedMarkers.java "$work_dir/app/app.jar"
jar tf "$work_dir/app/app.jar" > "$work_dir/jar-contents.txt"
grep -Eq '(^|/)seccomp-exec-x86_64$' "$work_dir/jar-contents.txt"
grep -Eq '(^|/)libseccomp_lock-x86_64\.so$' "$work_dir/jar-contents.txt"
grep -Eq '(^|/)libzstd-jni-1\.5\.6-6\.so$' "$work_dir/jar-contents.txt"
grep -Eq '(^|/)libsnappyjava\.so$' "$work_dir/jar-contents.txt"
grep -Eq '(^|/)libjffi-1\.2\.so$' "$work_dir/jar-contents.txt"
grep -Eq '(^|/)libjnidispatch\.so$' "$work_dir/jar-contents.txt"
grep -Eq '(^|/)libjansi\.so$' "$work_dir/jar-contents.txt"
grep -Eq '(^|/)libconscrypt_openjdk_jni-linux-x86_64\.so$' "$work_dir/jar-contents.txt"
if grep -Eq '(^|/)libpytorch_agent_bridge' "$work_dir/jar-contents.txt"; then
  echo 'Agent bridge unexpectedly bundled in agent-hive image' >&2
  exit 1
fi
if grep -aREq 'ifed\.jbf\.app|packages\.jetbrains\.team' \
  "$work_dir/app/LICENSE" "$work_dir/app/THIRD_PARTY_NOTICES.txt" "$work_dir/app/licenses"; then
  echo 'Hosted marker in agent-hive legal files' >&2
  exit 1
fi
if docker image inspect --format '{{json .Config.Env}}' "$image" |
  grep -Eq 'IFED_CI_CREDENTIALS|GITHUB_TOKEN|IFED_SOURCE_API_TOKEN'; then
  echo 'Credential name in agent-hive image configuration' >&2
  exit 1
fi
