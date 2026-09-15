#!/usr/bin/env bash
#
# Resolve which deployables a change set touches. Design notes: docs/deploy/ci-cd.md.
#
set -euo pipefail

SCRIPT_DIR=$(cd "$(dirname "$0")" && pwd)
REPO_ROOT=$(cd "$SCRIPT_DIR/../.." && pwd)
. "$SCRIPT_DIR/lib.sh"

usage() {
  cat <<'EOF'
Usage: affected.sh <base-sha>

Resolves the manifest from `./gradlew dumpDeployables` against the paths in
`git diff --name-only --no-renames <base-sha>...HEAD`. Writes deploy, libs, bridge,
wheels, any and tests_needed to $GITHUB_OUTPUT when set, and the whole resolution
to stdout.
A changed path that no deployable ships and no list ignores is fatal.
tests_needed is false only when every changed path is prose or CI machinery by prefix,
deploy config by layout (a `helm`, `stgn` or `prod` directory), or belongs solely to
deployables the manifest marks `tested = false`. Such a path still deploys.

Environment:
  IFED_DEPLOYABLES_JSON  manifest to resolve against, instead of running Gradle
  IFED_CHANGED_FILES     newline-separated paths, instead of running git diff
EOF
}

# Allowed to change without deploying anything: no artifact carries them.
# The build system and the CI machinery are in here too: they shape how a deployable is built,
# not what it is, and each one picks the change up on the next deploy it has a reason to run.
IGNORED_PREFIXES='[
  "docs", ".claude", "infra", ".devcontainer", ".run", "examples", "qodana.yaml",
  ".editorconfig", ".gitignore", "test.sh", "docker-compose.yaml", ".env", ".tmp",
  "gradlew", "gradlew.bat", "gradle", "gradle.properties", "settings.gradle.kts",
  "build.gradle.kts", "buildSrc", "script/common", "script/ci", ".dockerignore",
  ".github", ".gitmodules",
  "engine/pytorch/python/playground", "engine/pytorch/python/pyproject.toml",
  "engine/pytorch/python/uv.lock", "engine/pytorch/python/README.md",
  "engine/pytorch/python/diag-task/pyproject.toml",
  "artifactStorage/gcp/server", "engine/factory/inproc/server", "temporal/certs"
]'

# No test reads these, so a change set made only of them needs no tier. Narrower than
# IGNORED_PREFIXES: `examples`, `test.sh`, `docker-compose.yaml`, `.env` and `.dockerignore` deploy
# nothing but do decide test outcomes. The last three entries are instead covered by the always-on
# Affected job, which runs their suites and configures the root build script.
TEST_IRRELEVANT_PREFIXES='[
  "docs", ".claude", ".run", ".devcontainer", ".editorconfig", ".gitignore", "qodana.yaml",
  "script/ci", ".github", "build.gradle.kts"
]'


base=""
for arg in "$@"; do
  case "$arg" in
    -h|--help) usage; exit 0 ;;
    -*) die "unknown argument: $arg (usage: $0 <base-sha>)" ;;
    *)
      [[ -z "$base" ]] || die "too many arguments (usage: $0 <base-sha>)"
      base="$arg"
      ;;
  esac
done

command -v jq > /dev/null || die "jq is required"

manifest="${IFED_DEPLOYABLES_JSON:-}"
if [[ -z "$manifest" ]]; then
  manifest="$REPO_ROOT/build/ci/deployables.json"
  (cd "$REPO_ROOT" && ./gradlew -q dumpDeployables --no-configuration-cache >&2)
fi
[[ -f "$manifest" ]] || die "manifest not found: $manifest"

deleted=""
if [[ -n "${IFED_CHANGED_FILES+x}" ]]; then
  changed="$IFED_CHANGED_FILES"
else
  [[ -n "$base" ]] || die "missing <base-sha> (usage: $0 <base-sha>)"
  # --no-renames: a move changes the deployable it left, and rename detection reports only where
  # it landed. quotePath off: a C-quoted non-ASCII path matches no prefix.
  git_changed() { (cd "$REPO_ROOT" && git -c core.quotePath=false diff --name-only --no-renames "$@" "$base...HEAD"); }
  changed=$(git_changed)
  deleted=$(git_changed --diff-filter=D)
fi

result=$(printf '%s\n' "$changed" | jq -c -R -s \
  --argjson ignored "$IGNORED_PREFIXES" \
  --argjson testIrrelevant "$TEST_IRRELEVANT_PREFIXES" \
  --arg deleted "$deleted" \
  --slurpfile manifest "$manifest" \
  -f "$SCRIPT_DIR/affected.jq")

if [[ "$(jq -r '.shadowed | length' <<< "$result")" != "0" ]]; then
  echo "$0: these changed paths are ignored here but ship inside a deployable:" >&2
  jq -r '.shadowed[] | "  " + .' <<< "$result" >&2
  die "drop the ignore entry: it overrules the dependency graph"
fi

if [[ "$(jq -r '.unowned | length' <<< "$result")" != "0" ]]; then
  echo "$0: these changed paths belong to no deployable:" >&2
  jq -r '.unowned[] | "  " + .' <<< "$result" >&2
  die "claim them in a deployable's extraPaths (build.gradle.kts) or ignore them in $0"
fi

if [[ -n "${GITHUB_OUTPUT:-}" ]]; then
  {
    echo "deploy=$(jq -c '.deploy' <<< "$result")"
    echo "libs=$(jq -c '.libs' <<< "$result")"
    echo "bridge=$(jq -r '.bridge' <<< "$result")"
    echo "wheels=$(jq -r '.wheels' <<< "$result")"
    echo "any=$(jq -r '.any' <<< "$result")"
    echo "tests_needed=$(jq -r '.tests_needed' <<< "$result")"
  } >> "$GITHUB_OUTPUT"
fi

jq . <<< "$result"
