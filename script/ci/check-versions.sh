#!/usr/bin/env bash
#
# Blocking CI gate: published artifacts must not change under an unchanged version.
#
# Usage:
#   check-versions.sh <base-sha>
#
# Checks:
#   1. every deployable a named path reached (affected.sh's `.bumps`) is bumped against <base-sha>
#      and Maven versions are not already published
#   2. the bridge ABI lock matches the bridge sources
#   3. engine/pytorch/python version stamps are regenerated
#   4. uv locks resolve against the committed versions
#
# Environment:
#   IFED_SKIP_INDEX_CHECKS=1  — skip registry and lock-resolution checks
#
set -euo pipefail

exec 2>&1

SCRIPT_DIR=$(cd "$(dirname "$0")" && pwd)
REPO_ROOT=$(cd "$SCRIPT_DIR/../.." && pwd)
. "$SCRIPT_DIR/lib.sh"

base="${1:-}"
[[ -n "$base" ]] || die "missing <base-sha> (usage: $0 <base-sha>)"

cd "$REPO_ROOT"

# Up front, so a shallow clone or a garbage sha cannot pass the gate as "everything is new".
git rev-parse --verify --quiet "$base^{commit}" > /dev/null ||
  die "base commit is not readable: $base (a shallow clone needs fetch-depth: 0)"

failed=0
fail() {
  echo ""
  echo "$*"
  failed=1
}

echo "==> version bumps since $base"
affected=$("$SCRIPT_DIR/affected.sh" "$base")
# .bumps, not .affected: a global path fans out to everything but obliges no version.
rows=$(jq -r '.bumps[] | [.name, .file, .format, (.artifactUrl // "")] | @tsv' <<< "$affected")
if [[ -z "$rows" ]]; then
  echo "  no release candidate carries a version file"
else
  while IFS=$'\t' read -r name file format artifact_url; do
    [[ -n "$name" ]] || continue
    [[ -f "$file" ]] || die "$name declares a missing versionFile: $file"
    head_version=$(read_version "$format" < "$file") ||
      die "cannot read a $format version from $file"
    [[ -n "$head_version" ]] || die "cannot read a $format version from $file"
    if [[ "${IFED_SKIP_INDEX_CHECKS:-0}" != "1" && -n "$artifact_url" ]]; then
      if ! check_unpublished "$name" "$head_version" "$artifact_url"; then
        failed=1
      fi
    fi
    if ! git cat-file -e "$base:$file" 2> /dev/null; then
      echo "  $name: $file did not exist at $base ($head_version)"
      continue
    fi
    base_version=$(git show "$base:$file" | read_version "$format") ||
      die "cannot read $file at $base"
    [[ -n "$base_version" ]] || die "cannot read a $format version from $file at $base"
    if version_gt "$head_version" "$base_version"; then
      echo "  $name: $base_version -> $head_version"
    else
      paths=$(jq -r --arg name "$name" '.bumps[] | select(.name == $name) | (.paths // [])[] | "  " + .' <<< "$affected")
      fail "$name changed but its version did not: $file is $head_version at HEAD and \
$base_version at $base.
Published versions identify immutable artifacts; reusing $head_version can overwrite wheel
hashes or fail Maven publication. Raise the version in:
  $file
Triggered by:
$paths"
    fi
  done <<< "$rows"
fi

echo "==> bridge ABI lock"
if ! ./gradlew :engine:pytorch:agent:checkBridgeAbiLock --no-configuration-cache; then
  fail "bridge ABI lock check failed — see the Gradle output above."
fi

echo "==> version stamps"
# Hash the stamper's targets, not `git diff`: a locally dirty tree is not a stale stamp.
stamp_hashes() { git ls-files -z -- '*pyproject.toml' | xargs -0 shasum | sort; }
before=$(stamp_hashes)
if ! make -C engine/pytorch/python stamp-version > /dev/null; then
  fail "cannot run the version stamper. Fix it and re-run:
  make -C engine/pytorch/python stamp-version"
elif ! rewrote=$(comm -13 <(echo "$before") <(stamp_hashes)) || [[ -n "$rewrote" ]]; then
  fail "version stamps are stale: the stamper rewrote these files:
$(echo "$rewrote" | sed 's/^[0-9a-f]*  /  /')
A bumped library with unstamped '==' pins ships a version nothing depends on. Re-run and commit:
  make -C engine/pytorch/python stamp-version"
fi

echo "==> uv locks"
if [[ "${IFED_SKIP_INDEX_CHECKS:-0}" == "1" ]]; then
  echo "  skipped (IFED_SKIP_INDEX_CHECKS=1): resolution needs private index credentials"
else
  # Derived from the index, so the list cannot drift with .gitignore's uv.lock exceptions.
  lock_dirs=()
  while IFS= read -r lock; do
    lock_dirs+=("$(dirname "$lock")")
  done < <(git ls-files -- '*uv.lock')
  if [[ ${#lock_dirs[@]} -eq 0 ]]; then
    fail "no uv.lock is tracked - this check would be vacuous"
  fi
  for dir in "${lock_dirs[@]}"; do
    if lock_out=$(uv lock --check --project "$dir" 2>&1); then
      echo "  $dir: ok"
    else
      fail "$dir/uv.lock does not check out against $dir/pyproject.toml:
$lock_out
Re-lock and commit:
  uv lock --project $dir"
    fi
  done
fi

exit $failed
