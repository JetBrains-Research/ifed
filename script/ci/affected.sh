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
wheels, native_wheels, any, build_needed, tests_needed, huge_needed, sdk_needed, session_key_test_needed and native_needed to $GITHUB_OUTPUT when set,
and the whole resolution to stdout.
A changed path that no deployable ships and no list ignores is fatal.

Gate flags, one per job, each false only when no changed path owes that job:
  build_needed  false when every path is prose or CI machinery by prefix, deploy config
                by layout (a `helm`, `stgn` or `prod` directory), or belongs solely to
                deployables the manifest marks `tested = false`. Such a path still deploys.
  tests_needed  additionally false when every path is build machinery (BUILD_ONLY_PREFIXES
                or a module `build.gradle.kts`) or compose config (HUGE_ONLY_PREFIXES).
  huge_needed   as tests_needed, but compose config does owe the docker tier.
  sdk_needed    SDK/ABI/native code, Python fixtures, or machinery used by the SDK job.
  session_key_test_needed  auth/apikey deployment inputs or the session key test itself.
  native_needed build_needed or sdk_needed; shared host bridge preparation.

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
  "LICENSE", "SECURITY.md", "CONTRIBUTING.md",
  ".editorconfig", ".gitattributes", ".gitignore", "test.sh", "docker-compose.yaml", ".env", ".tmp",
  "gradlew", "gradlew.bat", "gradle", "gradle.properties", "settings.gradle.kts",
  "build.gradle.kts", "buildSrc", "script/common", "script/ci", "script/release", "script/infra", ".dockerignore",
  ".github", ".gitmodules",
  "engine/pytorch/python/playground", "engine/pytorch/python/pyproject.toml",
  "engine/pytorch/python/uv.lock", "engine/pytorch/python/README.md",
  "engine/pytorch/python/check_server_dependencies.py",
  "engine/pytorch/python/Makefile",
  "engine/pytorch/python/test-wheels.sh", "engine/pytorch/python/wheel-smoke.py",
  "engine/pytorch/python/diag-task/pyproject.toml",
  "artifactStorage/gcp/server", "engine/factory/inproc/server", "temporal/certs"
]'

# No test reads these, so a change set made only of them needs no tier. Narrower than
# IGNORED_PREFIXES: `examples`, `test.sh`, `docker-compose.yaml`, `.env` and `.dockerignore` deploy
# nothing but do decide test outcomes. The last three entries are instead covered by the always-on
# Affected job, which runs their suites and configures the root build script.
TEST_IRRELEVANT_PREFIXES='[
  "docs", ".claude", ".run", ".devcontainer", ".editorconfig", ".gitattributes", ".gitignore", "qodana.yaml",
  "LICENSE", "SECURITY.md", "CONTRIBUTING.md",
  "script/ci", "script/release", ".github", "build.gradle.kts",
  "tool/licenses", "tool/THIRD_PARTY_NOTICES.txt"
]'

# These decide what compiles and nothing else, so `build` proves them and no tier adds to that.
# A module `build.gradle.kts` joins them by name in affected.jq. The wrapper is not here:
# `gradle/wrapper` pins the Gradle version, which changes how the tiers run, not just what builds.
BUILD_ONLY_PREFIXES='[
  "buildSrc", "gradle.properties", "settings.gradle.kts"
]'

# The docker tier runs the compose stack, and it is the only job that reads these.
HUGE_ONLY_PREFIXES='[
  "docker-compose.yaml", ".env", ".dockerignore"
]'


# Inputs consumed by the SDK suite or its native build, independent of JVM test gates.
SDK_PREFIXES='[
  "engine/pytorch/python", "engine/pytorch/agent/src/main/cpp", "engine/pytorch/agent/src/main/rust",
  "engine/pytorch/agent/src/test/cpp",
  "engine/pytorch/agent/CMakeLists.txt", "engine/pytorch/agent/build.gradle.kts",
  "examples", "tool/src/main/resources/templates/pytorch",
  "buildSrc", "build.gradle.kts", "settings.gradle.kts", "gradle.properties",
  "gradle", "gradlew", "gradlew.bat", "test.sh", "script/ci/native-bridge.py",
  ".github/actions/prepare-native", ".github/workflows/native-cache.yaml"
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
  --argjson buildOnly "$BUILD_ONLY_PREFIXES" \
  --argjson hugeOnly "$HUGE_ONLY_PREFIXES" \
  --argjson sdkRelevant "$SDK_PREFIXES" \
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
    echo "native_wheels=$(jq -r '.native_wheels' <<< "$result")"
    echo "any=$(jq -r '.any' <<< "$result")"
    echo "build_needed=$(jq -r '.build_needed' <<< "$result")"
    echo "tests_needed=$(jq -r '.tests_needed' <<< "$result")"
    echo "huge_needed=$(jq -r '.huge_needed' <<< "$result")"
    echo "native_needed=$(jq -r '.native_needed' <<< "$result")"
    echo "sdk_needed=$(jq -r '.sdk_needed' <<< "$result")"
    echo "session_key_test_needed=$(jq -r '.session_key_test_needed' <<< "$result")"
  } >> "$GITHUB_OUTPUT"
fi

jq . <<< "$result"
