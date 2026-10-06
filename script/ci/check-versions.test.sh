#!/usr/bin/env bash
#
# Unit tests for check-versions.sh: the two pure version helpers, and the bump verdict against
# a throwaway git repo, so `git show <base>:<file>` reads something real.
#
# Usage:
#   check-versions.test.sh
#
set -euo pipefail

SCRIPT_DIR=$(cd "$(dirname "$0")" && pwd)
GATE="$SCRIPT_DIR/check-versions.sh"
. "$SCRIPT_DIR/lib.sh"
AFFECTED="$SCRIPT_DIR/affected.sh"

TMP_DIR=$(mktemp -d)
trap 'rm -rf "$TMP_DIR"' EXIT

# name, what the case expected, what it got
fail_case() {
  echo "FAIL  $1"
  echo "  expected: $2"
  echo "  actual:   $3"
  exit 1
}

# ---------------------------------------------------------------------------
# read_version / version_gt
# ---------------------------------------------------------------------------

# name, versionFormat, file content, expected version
check_version() {
  local name=$1 format=$2 input=$3 expected=$4
  local actual status=0
  actual=$(printf '%s' "$input" | read_version "$format") || status=$?
  if [[ $status -eq 0 && "$actual" == "$expected" ]]; then
    echo "PASS  $name"
  else
    fail_case "$name" "'$expected' at exit 0" "'$actual' at exit $status"
  fi
}

# name, versionFormat, file content, substring the failure must mention
check_version_fails() {
  local name=$1 format=$2 input=$3 expected=$4
  local actual status=0
  actual=$(read_version "$format" <<< "$input" 2>&1) || status=$?
  if [[ $status -ne 0 && "$actual" == *"$expected"* ]]; then
    echo "PASS  $name"
  else
    fail_case "$name" "non-zero exit mentioning '$expected' (exit was $status)" "$actual"
  fi
}

# name, candidate, incumbent, expected true|false
check_gt() {
  local name=$1 candidate=$2 incumbent=$3 expected=$4
  local actual=true
  version_gt "$candidate" "$incumbent" || actual=false
  if [[ "$actual" == "$expected" ]]; then
    echo "PASS  $name"
  else
    fail_case "$name" "version_gt $candidate $incumbent is $expected" "$actual"
  fi
}

check_version "plain drops the trailing newline" \
  plain $'1.0.0\n' '1.0.0'

check_version "plain reads a file with no trailing newline" \
  plain '1.0.0' '1.0.0'

check_version "plain drops surrounding whitespace and blank lines" \
  plain $'\n  1.0.0\t\n\n' '1.0.0'

check_version "pyproject reads the quoted version" \
  pyproject $'[project]\nname = "ifed-server-abi"\nversion = "1.2.3"\n' '1.2.3'

check_version "pyproject reads a version with no spaces around the equals sign" \
  pyproject $'[project]\nversion="1.2.3"\n' '1.2.3'

check_version "pyproject ignores a version in a later table" \
  pyproject $'[project]\nversion = "1.2.3"\n\n[tool.ifed]\nversion = "9.9.9"\n' '1.2.3'

check_version "pyproject ignores a version in a table that precedes [project]" \
  pyproject $'[tool.ifed]\nversion = "9.9.9"\n\n[project]\nversion = "1.2.3"\n' '1.2.3'

check_version "pyproject reads an indented version" \
  pyproject $'[project]\n  version = "3.4.5"\n' '3.4.5'

check_version_fails "an unparsable pyproject is fatal" \
  pyproject $'[project\nversion = "1.2.3"\n' 'not valid TOML'

check_version_fails "a pyproject carrying no project.version is fatal" \
  pyproject $'[tool.ifed]\nversion = "9.9.9"\n' 'no project.version'

check_version_fails "an unknown versionFormat is fatal" \
  toml '1.0.0' 'unknown versionFormat: toml'

check_gt "equal versions are not greater" '1.2.3' '1.2.3' false

check_gt "a decrease is not greater" '1.2.2' '1.2.3' false

check_gt "a patch increase is greater" '1.2.4' '1.2.3' true

check_gt "a multi-digit segment beats a lexically larger one" '1.10.0' '1.9.0' true

check_gt "a lexically larger but older version is not greater" '1.9.0' '1.10.0' false

check_gt "an added trailing segment is greater" '1.2.0' '1.2' true

check_gt "a dropped trailing segment is not greater" '1.2' '1.2.0' false

# ---------------------------------------------------------------------------
# The bump verdict, over a fixture manifest and a fixture repo
# ---------------------------------------------------------------------------

REPO="$TMP_DIR/repo"
STUB_BIN="$TMP_DIR/bin"
MANIFEST="$TMP_DIR/deployables.json"
mkdir -p "$REPO/script/ci" "$STUB_BIN"

cat > "$MANIFEST" << 'JSON'
{
  "projects": {},
  "deployables": {
    "lib-maven": {
      "kind": "maven-lib", "modules": [], "extraPaths": ["libmaven"],
      "stgn": null, "prod": null,
      "versionFile": "libmaven/VERSION", "versionFormat": "plain",
      "artifactUrl": "https://registry.invalid/lib/{version}/lib-{version}.jar"
    },
    "lib-plain": {
      "kind": "py-lib", "modules": [], "extraPaths": ["libplain"],
      "stgn": null, "prod": null,
      "versionFile": "libplain/VERSION", "versionFormat": "plain"
    },
    "lib-py": {
      "kind": "py-lib", "modules": [], "extraPaths": ["libpy"],
      "stgn": null, "prod": null,
      "versionFile": "libpy/pyproject.toml", "versionFormat": "pyproject"
    },
    "lib-py2": {
      "kind": "py-lib", "modules": [], "extraPaths": ["libpy2"],
      "stgn": null, "prod": null,
      "versionFile": "libpy2/pyproject.toml", "versionFormat": "pyproject"
    },
    "lib-new": {
      "kind": "py-lib", "modules": [], "extraPaths": ["libnew"],
      "stgn": null, "prod": null,
      "versionFile": "libnew/VERSION", "versionFormat": "plain"
    },
    "lib-blank": {
      "kind": "py-lib", "modules": [], "extraPaths": ["libblank"],
      "stgn": null, "prod": null,
      "versionFile": "libblank/VERSION", "versionFormat": "plain"
    },
    "lib-ghost": {
      "kind": "py-lib", "modules": [], "extraPaths": ["libghost"],
      "stgn": null, "prod": null,
      "versionFile": "libghost/VERSION", "versionFormat": "plain"
    },
    "svc": {
      "kind": "service", "modules": [], "extraPaths": ["svc"],
      "stgn": "svc/stgn/upgrade.sh", "prod": "svc/prod/upgrade.sh",
      "versionFile": null, "versionFormat": null
    }
  }
}
JSON

# Isolated from the caller's global git config: a global excludesFile or hook must not reach here.
git_fix() {
  git -C "$REPO" \
    -c user.name=ifed-test -c user.email=ifed-test@example.invalid \
    -c commit.gpgsign=false -c init.defaultBranch=main \
    -c core.excludesFile=/dev/null -c core.hooksPath=/dev/null "$@"
}

write() {
  mkdir -p "$(dirname "$REPO/$1")"
  printf '%s' "$2" > "$REPO/$1"
}

# Checks 2 and 3 shell out to Gradle and to a Makefile; both are stubbed to a no-op so only the
# bump verdict is under test. `uv` resolves everything but libfail, which makes check 4 observable.
printf '#!/bin/sh\nexit 0\n' > "$REPO/gradlew"
printf '#!/bin/sh\nexit 0\n' > "$STUB_BIN/make"
cat > "$STUB_BIN/uv" << 'STUB'
#!/bin/sh
case "$*" in
  *libfail*) echo "stub uv: refusing to resolve" >&2; exit 1 ;;
esac
exit 0
STUB
chmod +x "$REPO/gradlew" "$STUB_BIN/make" "$STUB_BIN/uv"
cat > "$STUB_BIN/curl" << 'STUB'
#!/bin/sh
for arg; do url=$arg; done
[ "$url" = 'https://registry.invalid/lib/1.0.1/lib-1.0.1.jar' ] || exit 9
printf '%s' "${IFED_TEST_REGISTRY_STATUS:-404}"
exit "${IFED_TEST_REGISTRY_EXIT:-0}"
STUB
chmod +x "$STUB_BIN/curl"

cp "$GATE" "$AFFECTED" "$SCRIPT_DIR/affected.jq" "$SCRIPT_DIR/lib.sh" "$REPO/script/ci/"
chmod +x "$REPO/script/ci/check-versions.sh" "$REPO/script/ci/affected.sh"

git_fix init -q
write libplain/VERSION $'1.0.0\n'
write libplain/src.txt 'a'
write libmaven/VERSION $'1.0.0\n'
write libmaven/src.txt 'a'
write libpy/src.txt 'a'
write libpy2/src.txt 'a'
write libblank/VERSION ''
write libblank/src.txt 'a'
write libnew/src.txt 'a'
write svc/main.kt 'a'
write libplain/uv.lock ''
cat > "$REPO/libpy/pyproject.toml" << 'TOML'
[tool.ifed]
version = "9.9.9"

[project]
name = "lib-py"
version = "1.2.3"
TOML
cat > "$REPO/libpy2/pyproject.toml" << 'TOML'
[project]
name = "lib-py2"
version = "0.9.0"
TOML
git_fix add -A
git_fix commit -q -m 'fixture base'
BASE=$(git_fix rev-parse HEAD)

write libplain/VERSION $'1.0.1\n'
write libmaven/VERSION $'1.0.1\n'
write libpy/src.txt 'b'
write libblank/VERSION $'2.0.0\n'
write libnew/VERSION $'0.1.0\n'
cat > "$REPO/libpy2/pyproject.toml" << 'TOML'
[project]
name = "lib-py2"
version = "0.10.0"
TOML
git_fix add -A
git_fix commit -q -m 'fixture head'

# base sha, newline-separated changed files, IFED_SKIP_INDEX_CHECKS value
run_gate() {
  PATH="$STUB_BIN:$PATH" \
    IFED_DEPLOYABLES_JSON="$MANIFEST" \
    IFED_CHANGED_FILES="$2" \
    IFED_SKIP_INDEX_CHECKS="$3" \
    GITHUB_OUTPUT='' \
    "$REPO/script/ci/check-versions.sh" "$1" 2>&1
}

# name, base sha, changed files, IFED_SKIP_INDEX_CHECKS, substring the output must mention
check_gate() {
  local name=$1 base=$2 files=$3 skip=$4 expected=$5
  local actual status=0
  actual=$(run_gate "$base" "$files" "$skip") || status=$?
  if [[ $status -eq 0 && "$actual" == *"$expected"* ]]; then
    echo "PASS  $name"
  else
    fail_case "$name" "exit 0 and output mentioning '$expected' (exit was $status)" "$actual"
  fi
}

# name, base sha, changed files, IFED_SKIP_INDEX_CHECKS, substring the failure must mention
check_gate_fails() {
  local name=$1 base=$2 files=$3 skip=$4 expected=$5
  local actual status=0
  actual=$(run_gate "$base" "$files" "$skip") || status=$?
  if [[ $status -ne 0 && "$actual" == *"$expected"* ]]; then
    echo "PASS  $name"
  else
    fail_case "$name" "non-zero exit mentioning '$expected' (exit was $status)" "$actual"
  fi
}

check_gate "a bumped plain VERSION passes" \
  "$BASE" 'libplain/src.txt' 0 \
  'lib-plain: 1.0.0 -> 1.0.1'

export IFED_TEST_REGISTRY_EXIT=7
check_gate "Maven source edits without a release do not require a bump or registry access" \
  "$BASE" 'libmaven/src.txt' 0 'no release candidate carries a version file'
unset IFED_TEST_REGISTRY_EXIT

check_gate "an unpublished Maven version passes" \
  "$BASE" $'libmaven/src.txt\nlibmaven/VERSION' 0 'lib-maven: 1.0.0 -> 1.0.1'

export IFED_TEST_REGISTRY_STATUS=200
check_gate_fails "an already-published Maven version fails despite the bump" \
  "$BASE" $'libmaven/src.txt\nlibmaven/VERSION' 0 'already published'
check_gate "fork checks skip registry access" \
  "$BASE" $'libmaven/src.txt\nlibmaven/VERSION' 1 'lib-maven: 1.0.0 -> 1.0.1'

for status in 401 403 500; do
  export IFED_TEST_REGISTRY_STATUS=$status
  check_gate_fails "registry HTTP $status cannot count as an unpublished version" \
    "$BASE" $'libmaven/src.txt\nlibmaven/VERSION' 0 "registry returned HTTP $status"
done
export IFED_TEST_REGISTRY_EXIT=7
check_gate_fails "a registry network failure cannot count as an unpublished version" \
  "$BASE" $'libmaven/src.txt\nlibmaven/VERSION' 0 'registry request failed'
unset IFED_TEST_REGISTRY_STATUS IFED_TEST_REGISTRY_EXIT

check_gate "a bumped pyproject with a multi-digit segment passes" \
  "$BASE" 'libpy2/src.txt' 0 \
  'lib-py2: 0.9.0 -> 0.10.0'

check_gate_fails "an unbumped library fails the gate" \
  "$BASE" 'libpy/src.txt' 0 \
  'lib-py changed but its version did not'

check_gate_fails "an unchanged version reports the triggering source path" \
  "$BASE" 'libpy/src.txt' 0 \
  $'Triggered by:\n  libpy/src.txt'

check_gate_fails "a pyproject is compared on project.version, not a decoy table" \
  "$BASE" 'libpy/src.txt' 0 \
  'is 1.2.3 at HEAD and 1.2.3 at'

check_gate "a deployable with no version file passes" \
  "$BASE" 'svc/main.kt' 0 \
  'no release candidate carries a version file'

check_gate "a version file absent at base passes as new" \
  "$BASE" 'libnew/src.txt' 0 \
  'lib-new: libnew/VERSION did not exist at'

check_gate_fails "an unreadable version at base is not mistaken for a new file" \
  "$BASE" 'libblank/src.txt' 0 \
  'cannot read a plain version from libblank/VERSION at'

check_gate_fails "a declared version file missing at HEAD fails" \
  "$BASE" 'libghost/src.txt' 0 \
  'lib-ghost declares a missing versionFile: libghost/VERSION'

check_gate_fails "an unknown base sha fails loudly" \
  '0000000000000000000000000000000000000000' 'libnew/src.txt' 0 \
  'base commit is not readable'

check_gate_fails "a base ref that does not exist fails loudly" \
  'origin/no-such-branch' 'libplain/src.txt' 0 \
  'a shallow clone needs fetch-depth: 0'

check_gate_fails "a missing base argument fails with the usage line" \
  '' 'libplain/src.txt' 0 \
  'missing <base-sha>'

# Tracked, and the one project the stub uv refuses.
write libfail/uv.lock ''
git_fix add -A
git_fix commit -q -m 'fixture lock that cannot resolve'

check_gate_fails "an unresolvable uv lock fails the gate and surfaces uv's output" \
  "$BASE" 'libplain/src.txt' 0 \
  'stub uv: refusing to resolve'

check_gate "IFED_SKIP_INDEX_CHECKS=1 skips the uv lock check" \
  "$BASE" 'libplain/src.txt' 1 \
  'skipped (IFED_SKIP_INDEX_CHECKS=1)'

check_gate_fails "IFED_SKIP_INDEX_CHECKS=1 does not weaken the bump verdict" \
  "$BASE" 'libpy/src.txt' 1 \
  'lib-py changed but its version did not'

git_fix rm -q --cached libplain/uv.lock libfail/uv.lock
git_fix commit -q -m 'fixture with no tracked lock'

check_gate_fails "no tracked uv.lock fails instead of passing vacuously" \
  "$BASE" 'libplain/src.txt' 0 \
  'no uv.lock is tracked'

echo "all check-versions.sh tests passed"
