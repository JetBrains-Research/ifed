#!/usr/bin/env bash
#
# Unit tests for affected.sh, run against a fixture manifest: the live one moves with the modules.
#
# Usage:
#   affected.test.sh
#
set -euo pipefail

SCRIPT_DIR=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$SCRIPT_DIR/../.." && pwd)
AFFECTED="$SCRIPT_DIR/affected.sh"

TMP_DIR=$(mktemp -d)
trap 'rm -rf "$TMP_DIR"' EXIT
FIXTURE="$TMP_DIR/deployables.json"

cat > "$FIXTURE" << 'JSON'
{
  "projects": {
    "common/std": ":common:std",
    "driver/core": ":driver:core",
    "driver/server": ":driver:server",
    "engine": ":engine",
    "auth/bearer": ":auth:bearer",
    "engine/pytorch/agent": ":engine:pytorch:agent",
    "meter/server": ":meter:server",
    "tool": ":tool"
  },
  "deployables": {
    "driver": {
      "kind": "service",
      "modules": ["common/std", "driver/core", "driver/server"],
      "extraPaths": ["driver/helm", "driver/stgn", "driver/prod", "driver/server/Dockerfile"],
      "stgn": "driver/stgn/upgrade.sh",
      "prod": "driver/prod/upgrade.sh",
      "versionFile": null,
      "versionFormat": null
    },
    "meter": {
      "kind": "service",
      "modules": ["common/std", "meter/server"],
      "extraPaths": ["meter/helm"],
      "stgn": "meter/stgn/upgrade.sh",
      "prod": "meter/prod/upgrade.sh",
      "versionFile": null,
      "versionFormat": null
    },
    "agent-hive": {
      "kind": "service",
      "modules": ["common/std"],
      "extraPaths": ["agent/hive/helm"],
      "stgn": "agent/hive/stgn/upgrade.sh",
      "prod": "agent/hive/prod/upgrade.sh",
      "versionFile": null,
      "versionFormat": null
    },
    "api-gate": {
      "kind": "service",
      "modules": [],
      "extraPaths": ["api-gate"],
      "stgn": "api-gate/stgn/upgrade.sh",
      "prod": "api-gate/prod/upgrade.sh",
      "versionFile": null,
      "versionFormat": null,
      "tested": false
    },
    "oauth-bearer": {
      "kind": "service",
      "modules": ["auth/bearer"],
      "extraPaths": ["auth/bearer"],
      "stgn": "auth/bearer/stgn/upgrade.sh",
      "prod": "auth/bearer/prod/upgrade.sh",
      "versionFile": null,
      "versionFormat": null,
      "tested": false
    },
    "oauth-apikey": {
      "kind": "service",
      "modules": [],
      "extraPaths": ["auth/apikey"],
      "stgn": "auth/apikey/stgn/upgrade.sh",
      "prod": "auth/apikey/prod/upgrade.sh",
      "versionFile": null,
      "versionFormat": null
    },
    "tool": {
      "kind": "cli",
      "modules": ["common/std", "engine/pytorch/agent", "tool"],
      "extraPaths": [],
      "stgn": "tool/stgn/upgrade.sh",
      "prod": "tool/prod/upgrade.sh",
      "versionFile": null,
      "versionFormat": null
    },
    "ifed": {
      "kind": "py-lib",
      "modules": [],
      "extraPaths": ["engine/pytorch/python/sdk"],
      "stgn": null,
      "prod": null,
      "versionFile": "engine/pytorch/python/VERSION",
      "versionFormat": "plain"
    },
    "pytorch-agent-bridge": {
      "kind": "native-dep",
      "modules": [],
      "extraPaths": ["engine/pytorch/agent/src/main/cpp", "engine/pytorch/agent/src/main/rust"],
      "stgn": null,
      "prod": null,
      "versionFile": null,
      "versionFormat": null
    }
  }
}
JSON

# Reports a resolver that exited non-zero where the test expected a result. Exits the suite.
died() {
  local name=$1 status=$2 out=$3
  [[ $status -ne 0 ]] || return 0
  echo "FAIL  $name"
  echo "  resolver exited $status:"
  echo "$out" | sed 's/^/    /'
  exit 1
}

# name, newline-separated changed files, jq filter over the result, expected compact JSON, manifest
check() {
  local name=$1 files=$2 filter=$3 expected=$4 manifest=${5:-$FIXTURE}
  local actual out status=0
  out=$(
    IFED_DEPLOYABLES_JSON="$manifest" IFED_CHANGED_FILES="$files" GITHUB_OUTPUT='' \
      "$AFFECTED" 2>&1
  ) || status=$?
  died "$name" "$status" "$out"
  actual=$(jq -c "$filter" <<< "$out")
  if [[ "$actual" == "$expected" ]]; then
    echo "PASS  $name"
  else
    echo "FAIL  $name"
    echo "  expected: $expected"
    echo "  actual:   $actual"
    exit 1
  fi
}

# name, newline-separated changed files, substring the failure must mention, manifest
# Every expected fragment must appear: the changed path alone is echoed by unrelated errors too.
check_fails() {
  local name=$1 files=$2 manifest=$3
  shift 3
  local actual status=0 want missing=()
  actual=$(
    IFED_DEPLOYABLES_JSON="$manifest" IFED_CHANGED_FILES="$files" GITHUB_OUTPUT='' \
      "$AFFECTED" 2>&1
  ) || status=$?
  for want in "$@"; do
    [[ "$actual" == *"$want"* ]] || missing+=("$want")
  done
  if [[ $status -ne 0 && ${#missing[@]} -eq 0 ]]; then
    echo "PASS  $name"
  else
    echo "FAIL  $name"
    echo "  expected: non-zero exit mentioning $(printf "'%s' " "$@")(exit was $status)"
    [[ ${#missing[@]} -eq 0 ]] || echo "  missing:  $(printf "'%s' " "${missing[@]}")"
    echo "  actual:   $actual"
    exit 1
  fi
}

# The two test-only ignore entries are correct only while nothing ships them.
SHADOW_FIXTURE="$TMP_DIR/shadowed.json"
jq '.projects["artifactStorage/gcp/server"] = ":artifactStorage:gcp:server"
    | .deployables.driver.modules += ["artifactStorage/gcp/server"]' \
  "$FIXTURE" > "$SHADOW_FIXTURE"

check "leaf module hits only its dependents" \
  'driver/server/src/main/kotlin/Main.kt' \
  '.affected' \
  '["driver"]'

check "shared module hits every dependent" \
  'common/std/src/main/kotlin/Std.kt' \
  '.affected' \
  '["agent-hive","driver","meter","tool"]'

check "longest prefix wins over shorter" \
  'engine/pytorch/agent/src/main/kotlin/Bridge.kt' \
  '.affected' \
  '["tool"]'

check "extraPaths prefix match" \
  $'api-gate/nginx.conf\nmeter/helm/values.yaml' \
  '.affected' \
  '["api-gate","meter"]'

# No fan-out: the build system shapes how a deployable is built, not what it is, and each one
# picks the change up on the next deploy it has a reason to run.
check "a build-system path deploys nothing" \
  'gradle.properties' \
  '[.affected, .any, .unowned]' \
  '[[],false,[]]'

check "a workflow change deploys nothing" \
  '.github/workflows/cd.yaml' \
  '[.affected, .any, .unowned]' \
  '[[],false,[]]'

check "release packaging runs in the always-on CI job" \
  $'script/release/package-cli.sh\nscript/release/check-cli.py' \
  '[.affected, .unowned, .build_needed, .tests_needed]' \
  '[[],[],false,false]'

for path in engine/pytorch/python/test-wheels.sh engine/pytorch/python/wheel-smoke.py; do
  check "wheel test tooling triggers SDK tests without deployment: $path" \
    "$path" \
    '[.affected, .unowned, .sdk_needed]' \
    '[[],[],true]'
done

check_fails "an ignored path that ships inside a deployable is fatal" \
  'artifactStorage/gcp/server/src/main/kotlin/Main.kt' \
  "$SHADOW_FIXTURE" \
  'overrules the dependency graph' \
  'artifactStorage/gcp/server'

check "the same path is ignored while nothing ships it" \
  'artifactStorage/gcp/server/src/main/kotlin/Main.kt' \
  '[.affected, .shadowed]' \
  '[[],[]]'

check "a .github file outside workflows is ignored, not unowned" \
  '.github/CODEOWNERS' \
  '[.affected, .unowned]' \
  '[[],[]]'

check "cloud provisioning scripts ship no runtime artifact" \
  $'script/infra/configure-cd.sh\nscript/infra/migrate-secret-names.sh' \
  '[.affected, .unowned]' \
  '[[],[]]'

check "a submodule change is ignored, not unowned" \
  '.gitmodules' \
  '[.affected, .unowned]' \
  '[[],[]]'

check "docs-only marks nothing" \
  $'docs/deploy/README.md\n.claude/plans/ci-cd.md' \
  '[.affected, .any, .unowned]' \
  '[[],false,[]]'

check "public policy files need no deployment or test tier" \
  $'LICENSE\nSECURITY.md\nCONTRIBUTING.md' \
  '[.affected, .unowned, .tests_needed]' \
  '[[],[],false]'

check "output shape is stable" \
  $'engine/pytorch/python/sdk/ifed/__init__.py\nengine/pytorch/agent/src/main/cpp/training_loop.cpp' \
  '[(keys_unsorted | sort), .deploy, .libs, .tool, .bridge, .wheels, .bumps]' \
  '[["affected","any","bridge","build_needed","bumps","changed","deploy","huge_needed","libs","native_needed","native_wheels","sdk_needed","session_key_test_needed","shadowed","tests_needed","tool","unowned","wheels"],["tool"],["ifed"],true,true,true,[{"name":"ifed","file":"engine/pytorch/python/VERSION","format":"plain","paths":["engine/pytorch/python/sdk/ifed/__init__.py"]}]]'

# SDK gating is independent of the JVM/deployment closure.
for path in engine/pytorch/python/sdk/src/ifed/task.py \
            engine/pytorch/python/sdk/tests/test_builder.py \
            engine/pytorch/python/uv.lock \
            engine/pytorch/agent/src/main/cpp/training_loop.cpp \
            engine/pytorch/agent/src/main/rust/src/lib.rs \
            engine/pytorch/agent/src/main/rust/Cargo.lock \
            engine/pytorch/agent/src/test/cpp/dataset_validation_test.cpp \
            engine/pytorch/agent/CMakeLists.txt \
            engine/pytorch/agent/build.gradle.kts \
            examples/pytorch-text-session/tokenizer.json \
            buildSrc/src/main/kotlin/kotlin-jvm.gradle.kts \
            script/ci/native-bridge.py; do
  check "SDK runs for $path" "$path" '.sdk_needed' 'true'
done
check "Rust wrapper changes deploy the bridge" 'engine/pytorch/agent/src/main/rust/src/lib.rs' \
  '[.bridge, .sdk_needed, .unowned]' '[true,true,[]]'
for path in docs/tasks/pytorch/README.md driver/core/src/main/kotlin/DriverCore.kt \
            engine/pytorch/agent/src/main/kotlin/PytorchAgentEngine.kt \
            docker-compose.yaml .github/CODEOWNERS script/ci/affected.jq \
            script/ci/test_session_key_deploy.py; do
  check "SDK skips $path" "$path" '.sdk_needed' 'false'
done
check "an empty diff still runs SDK tests" '' '.sdk_needed' 'true'
check "SDK machinery can run without the JVM build" 'script/ci/native-bridge.py' \
  '[.build_needed, .sdk_needed]' '[false,true]'
check "CI workflow edits use the always-on checks without heavy jobs" '.github/workflows/ci.yaml' \
  '[.build_needed, .tests_needed, .huge_needed, .sdk_needed, .native_needed]' \
  '[false,false,false,false,false]'
ABI_FIXTURE="$TMP_DIR/abi-deployables.json"
jq '.deployables["ifed-agent-abi"] = {kind: "py-lib", extraPaths: ["engine/pytorch/python/abi"]}' \
  "$FIXTURE" > "$ABI_FIXTURE"
check "ABI changes run SDK tests" 'engine/pytorch/python/abi/agent/src/ifed_agent_abi/__init__.py' \
  '.sdk_needed' 'true' "$ABI_FIXTURE"

# One square: the CLI is a matrix entry beside the services, not a stage of its own.
check "the deploy matrix holds the tool and the services together" \
  $'tool/src/main/kotlin/Main.kt\nmeter/server/src/main/kotlin/Main.kt' \
  '.deploy' \
  '["meter","tool"]'

check "a library alone deploys nothing" \
  'engine/pytorch/python/sdk/ifed/__init__.py' \
  '[.deploy, .libs]' \
  '[[],["ifed"]]'

check "ignored paths mark nothing and are not unowned" \
  $'README.md\ndocs/deploy/ci-cd.md\nengine/pytorch/python/uv.lock\ntemporal/certs/ca.cert\n.gitattributes' \
  '[.affected, .any, .unowned]' \
  '[[],false,[]]'

check "a docs-only change needs no test tier" \
  $'docs/deploy/README.md\n.claude/plans/ci-cd.md\nqodana.yaml\n.gitignore' \
  '[.any, .tests_needed]' \
  '[false,false]'

check "reviewed CLI notices run only the always-on release gate" \
  $'tool/THIRD_PARTY_NOTICES.txt\ntool/licenses/SOURCES.txt' \
  '[.affected, .build_needed, .tests_needed, .huge_needed]' \
  '[["tool"],false,false,false]'

# `examples` and `test.sh` deploy nothing, so the ignore list holds them - but the suite reads them.
check "a change the deploy graph ignores can still need the tiers" \
  $'examples/kotlin-sum/plan.kts\ntest.sh' \
  '[.any, .tests_needed]' \
  '[false,true]'

check "one code path among docs needs the tiers" \
  $'docs/deploy/README.md\ndriver/server/src/main/kotlin/Main.kt' \
  '.tests_needed' \
  'true'

# No tier compiles or routes through these, so a change confined to them buys nothing by running.
check "a change confined to untested deployables needs no tier" \
  $'api-gate/helm/values.yaml\nauth/bearer/Dockerfile' \
  '[.affected, .tests_needed]' \
  '[["api-gate","oauth-bearer"],false]'

check "an untested deployable claiming a module is still untested" \
  'auth/bearer/src/main/kotlin/Main.kt' \
  '[.affected, .tests_needed]' \
  '[["oauth-bearer"],false]'

# One tested deployable in the set is enough: the tiers are owed for the whole change.
check "an untested deployable beside a tested one needs the tiers" \
  $'api-gate/helm/values.yaml\ndriver/server/Dockerfile' \
  '[.affected, .tests_needed]' \
  '[["api-gate","driver"],true]'

# Deploy config skips the tiers but must still deploy: cd.yaml reads it, no tier does.
check "a helm change deploys without needing the tiers" \
  'driver/helm/values.yaml' \
  '[.affected, .deploy, .tests_needed]' \
  '[["driver"],["driver"],false]'

check "the stgn and prod upgrade scripts deploy without needing the tiers" \
  $'driver/stgn/upgrade.sh\ntool/prod/upgrade.sh' \
  '[.deploy, .tests_needed]' \
  '[["driver","tool"],false]'

# A `prod` directory is deploy config wherever it sits; a file merely named so is not.
check "a Dockerfile beside the helm chart still needs the tiers" \
  $'driver/helm/values.yaml\ndriver/server/Dockerfile' \
  '[.deploy, .tests_needed]' \
  '[["driver"],true]'

# script/ci runs its own suites in jobs no tier gate reaches.
check "a resolver change needs no tier" \
  $'script/ci/affected.sh\nscript/ci/affected.test.sh' \
  '[.any, .tests_needed]' \
  '[false,false]'

# The affected job checks CI machinery and the root build file without scheduling the tiers.
check "the CI machinery and the root build file owe no job at all" \
  $'.github/workflows/ci.yaml\nbuild.gradle.kts' \
  '[.build_needed, .tests_needed, .huge_needed]' \
  '[false,false,false]'

check "the session key test runs for its deployment inputs" \
  $'auth/apikey/stgn/values.yaml\nscript/common/upgrade.sh' \
  '.session_key_test_needed' \
  'true'

check "the session key test runs for its test code" \
  'script/ci/test_session_key_deploy.py' \
  '.session_key_test_needed' \
  'true'

check "an action upgrade does not exercise the session key chart" \
  '.github/workflows/ci.yaml' \
  '.session_key_test_needed' \
  'false'

# Build machinery decides what compiles, so the build job proves it and no tier adds to that.
check "build machinery owes the build job and no tier" \
  $'buildSrc/src/main/kotlin/kotlin-jvm.gradle.kts\ngradle.properties\nsettings.gradle.kts' \
  '[.build_needed, .tests_needed, .huge_needed]' \
  '[true,false,false]'

# The prefix above names the root file; a module build file is build machinery that still deploys.
check "a module build file owes the build job and still deploys" \
  'driver/core/build.gradle.kts' \
  '[.deploy, .build_needed, .tests_needed, .huge_needed]' \
  '[["driver"],true,false,false]'

# The wrapper pins the Gradle version, which changes how the tiers run, not just what compiles.
check "the gradle wrapper owes every job" \
  'gradle/wrapper/gradle-wrapper.properties' \
  '[.build_needed, .tests_needed, .huge_needed]' \
  '[true,true,true]'

# Marking nothing proves nothing: an unplaceable path is ignored for deploys and owes every job.
check "an unplaceable path marks nothing and still needs every job" \
  $'examples/kotlin-sum/plan.kts\ntest.sh' \
  '[.affected, .build_needed, .tests_needed, .huge_needed]' \
  '[[],true,true,true]'

# The docker tier runs the compose stack, so its env decides that tier's outcome and no other's.
check "the compose stack and its env owe the docker tier alone" \
  $'docker-compose.yaml\n.env\n.dockerignore' \
  '[.build_needed, .tests_needed, .huge_needed]' \
  '[true,false,true]'

# The strongest claim in the set wins: one logic path drags every job back in.
check "one logic path among build machinery owes every job" \
  $'gradle.properties\ndriver/core/src/main/kotlin/Main.kt' \
  '[.build_needed, .tests_needed, .huge_needed]' \
  '[true,true,true]'

# An empty diff is a broken base, not a change set worth skipping every tier for.
check "an empty change set still needs every job" \
  '' \
  '[.changed, .build_needed, .tests_needed, .huge_needed]' \
  '[[],true,true,true]'

check "a README inside a module still marks it" \
  'tool/src/main/resources/templates/pytorch/README.md' \
  '[.affected, .unowned]' \
  '[["tool"],[]]'

# Only the diagnostic plan source ships; its standalone project pin does not.
DIAG_FIXTURE="$TMP_DIR/diag.json"
jq '.deployables["agent-sdk"] = {
      "kind": "maven-lib", "modules": [],
      "extraPaths": ["engine/pytorch/python/diag-task/plan.py"],
      "stgn": null, "prod": null,
      "versionFile": "agent/VERSION", "versionFormat": "plain"
    }' "$FIXTURE" > "$DIAG_FIXTURE"

check "a plan source marks the SDK without requesting a Maven release" \
  'engine/pytorch/python/diag-task/plan.py' \
  '[.affected, .libs, .bumps, .tests_needed]' \
  '[["agent-sdk"],[],[],true]' \
  "$DIAG_FIXTURE"

check "changing the Maven version file requests publication and a bump" \
  $'engine/pytorch/python/diag-task/plan.py\nagent/VERSION' \
  '[.libs, .bumps]' \
  '[["agent-sdk"],[{"name":"agent-sdk","file":"agent/VERSION","format":"plain","paths":["engine/pytorch/python/diag-task/plan.py","agent/VERSION"]}]]' \
  "$DIAG_FIXTURE"

jq '.deployables["agent-sdk"].modules = ["engine/pytorch/agent"]' \
  "$DIAG_FIXTURE" > "$TMP_DIR/maven-module.json"
for path in src/test/kotlin/WorkerTest.kt build.gradle.kts src/main/kotlin/Worker.kt; do
  needs_tests=true
  if [[ "$path" == build.gradle.kts ]]; then needs_tests=false; fi
  check "SDK module edits retain build/test gates without implicit publication: $path" \
    "engine/pytorch/agent/$path" \
    '[.affected, .libs, .bumps, .build_needed, .tests_needed]' \
    "[[\"agent-sdk\",\"tool\"],[],[],true,$needs_tests]" \
    "$TMP_DIR/maven-module.json"
done

jq '.deployables["agent-sdk"].extraPaths = ["engine/pytorch/python/diag-task"]' \
  "$DIAG_FIXTURE" > "$TMP_DIR/ignored-claim.json"
check_fails "an ignored extraPaths claim is fatal" \
  'engine/pytorch/python/diag-task/pyproject.toml' \
  "$TMP_DIR/ignored-claim.json" \
  'overrules the dependency graph' 'engine/pytorch/python/diag-task/pyproject.toml'

jq '.deployables["agent-sdk"].versionFile = "engine/pytorch/python/diag-task/pyproject.toml"' \
  "$DIAG_FIXTURE" > "$TMP_DIR/ignored-version.json"
check_fails "an ignored versionFile claim is fatal" \
  'engine/pytorch/python/diag-task/pyproject.toml' \
  "$TMP_DIR/ignored-version.json" \
  'overrules the dependency graph' 'engine/pytorch/python/diag-task/pyproject.toml'

check "the stamped pin beside it obliges none" \
  'engine/pytorch/python/diag-task/pyproject.toml' \
  '[.affected, .bumps, .unowned]' \
  '[[],[],[]]' \
  "$DIAG_FIXTURE"

jq '.deployables["agent-sdk"].artifactUrl = "https://registry.invalid/{version}/sdk.jar"' \
  "$DIAG_FIXTURE" > "$TMP_DIR/publication.json"
check "Maven bump rows retain the publication URL template" \
  'agent/VERSION' \
  '.bumps[0].artifactUrl' \
  '"https://registry.invalid/{version}/sdk.jar"' \
  "$TMP_DIR/publication.json"

# :engine is a Gradle container project: it owns the path but ships in no deployable.
check_fails "a path under a container project is unowned" \
  'engine/notes.txt' \
  "$FIXTURE" \
  'belong to no deployable' \
  'claim them in a deployable'"'"'s extraPaths' \
  'engine/notes.txt'

# The git path needs a real repo: renames, deletions and path quoting exist only in git's output.
# affected.sh derives its root from its own location, so the fixture gets its own copy.
REPO="$TMP_DIR/repo"
git_fix() {
  git -C "$REPO" \
    -c user.name=ifed-test -c user.email=ifed-test@example.invalid \
    -c commit.gpgsign=false -c core.excludesFile=/dev/null -c core.hooksPath=/dev/null "$@"
}

git_fixture() {
  rm -rf "$REPO"
  mkdir -p "$REPO/script/ci" "$REPO/driver/server/src/main/kotlin" "$REPO/engine" "$REPO/docs"
  cp "$AFFECTED" "$SCRIPT_DIR/affected.jq" "$SCRIPT_DIR/lib.sh" "$REPO/script/ci/"
  echo 'fun main() {}' > "$REPO/driver/server/src/main/kotlin/Main.kt"
  echo 'notes' > "$REPO/engine/notes.txt"
  git_fix -c init.defaultBranch=main init -q
  # Pin the hostile default: a developer's global quotePath=false would make this suite lie.
  git_fix config core.quotePath true
  git_fix add -A
  git_fix commit -qm base
  git_fix rev-parse HEAD
}

# name, mutation to commit on top of the fixture, jq filter over the result, expected compact JSON
check_git() {
  local name=$1 mutate=$2 filter=$3 expected=$4
  local base actual out status=0
  base=$(git_fixture)
  ( cd "$REPO" && eval "$mutate" ) && git_fix add -A && git_fix commit -qm change > /dev/null
  out=$(
    IFED_DEPLOYABLES_JSON="$FIXTURE" GITHUB_OUTPUT='' \
      "$REPO/script/ci/affected.sh" "$base" 2>&1
  ) || status=$?
  died "$name" "$status" "$out"
  actual=$(jq -c "$filter" <<< "$out")
  if [[ "$actual" == "$expected" ]]; then
    echo "PASS  $name"
  else
    echo "FAIL  $name"
    echo "  expected: $expected"
    echo "  actual:   $actual"
    exit 1
  fi
}

# Rename detection reports only where the file landed, so the deployable it left looks untouched.
check_git "a move out of a module still marks that module" \
  'git mv driver/server/src/main/kotlin/Main.kt docs/Main.kt' \
  '[.affected, .unowned]' \
  '[["driver"],[]]'

check_git "a deletion marks its owner" \
  'rm driver/server/src/main/kotlin/Main.kt' \
  '[.affected, .unowned]' \
  '[["driver"],[]]'

# Same path, alive, is unowned (see the container-project case above) - but deleted it owns nothing.
check_git "a deleted path cannot be unowned" \
  'rm engine/notes.txt' \
  '[.affected, .unowned]' \
  '[[],[]]'

check_git "a non-ASCII path is not C-quoted" \
  'touch "driver/server/src/main/kotlin/Münze.kt"' \
  '[.affected, .unowned]' \
  '[["driver"],[]]'

# ---------------------------------------------------------------------------
# the live manifest
# ---------------------------------------------------------------------------

# The tool's prod promotion is the only caller of promote-deps.sh, so a native-dep path outside
# the tool's closure mirrors no deps to prod.
assert_bridge_implies_tool() {
  local manifest paths p probe out
  manifest="$ROOT/build/ci/deployables.json"
  (cd "$ROOT" && ./gradlew -q dumpDeployables --no-configuration-cache >&2)
  paths=$(jq -r '.deployables[] | select(.kind == "native-dep") | .extraPaths[]?' "$manifest")
  if [ -z "$paths" ]; then
    echo "no native-dep declares an extraPath - this check would be vacuous"
    return 0
  fi
  while IFS= read -r p; do
    probe="$p"
    [ -d "$ROOT/$p" ] && probe="$p/probe.txt"
    out=$(IFED_DEPLOYABLES_JSON="$manifest" IFED_CHANGED_FILES="$probe" GITHUB_OUTPUT='' \
      "$AFFECTED" 2>&1) || { echo "$p: the resolver rejected it: $out"; continue; }
    [ "$(jq -r '.bridge and (.tool | not)' <<< "$out")" = "false" ] ||
      echo "$p sets bridge without tool, so the tool never promotes and no deps reach prod"
  done <<< "$paths"
}

out=$(assert_bridge_implies_tool)
if [ -z "$out" ]; then
  echo "PASS  the bridge cannot ship without the tool"
else
  echo "FAIL  the bridge cannot ship without the tool"
  printf '%s\n' "$out" | sed 's/^/  /'
  exit 1
fi

for path in Makefile test-wheels.sh wheel-smoke.py; do
  check "Python orchestration tests without publishing packages: $path" \
    "engine/pytorch/python/$path" \
    '[.affected, .bumps, .unowned, .sdk_needed]' \
    '[[],[],[],true]' \
    "$ROOT/build/ci/deployables.json"
done

check "Reloader values deploy Temporal without running the test tiers" \
  'temporal/helm/reloader-values.yaml' \
  '[.affected, .deploy, .unowned, .build_needed, .tests_needed, .huge_needed]' \
  '[["temporal"],["temporal"],[],false,false,false]' \
  "$ROOT/build/ci/deployables.json"

for package in agent server; do
  for path in pyproject.toml "src/ifed_${package}_abi/__init__.py"; do
    check "ABI package changes still require their own release: $package/$path" \
      "engine/pytorch/python/abi/$package/$path" \
      '[.libs, [.bumps[].name], .unowned, .sdk_needed]' \
      "[[\"ifed-$package-abi\"],[\"ifed-$package-abi\"],[],true]" \
      "$ROOT/build/ci/deployables.json"
  done
done

for path in abi/agent/hatch_build.py Dockerfile.native-wheel; do
  check "native wheel packaging still requires an agent ABI release: $path" \
    "engine/pytorch/python/$path" \
    '[.libs, [.bumps[].name], .unowned, .sdk_needed]' \
    '[["ifed-agent-abi"],["ifed-agent-abi"],[],true]' \
    "$ROOT/build/ci/deployables.json"
done

for path in sdk/src/ifed/task.py abi/server/src/ifed_server_abi/__init__.py; do
  check "pure Python changes reuse published native wheels: $path" \
    "engine/pytorch/python/$path" '[.wheels, .native_wheels]' '[true,false]' \
    "$ROOT/build/ci/deployables.json"
done

for path in engine/pytorch/python/abi/agent/pyproject.toml \
            engine/pytorch/python/abi/agent/hatch_build.py \
            engine/pytorch/python/Dockerfile.native-wheel \
            engine/pytorch/agent/src/main/cpp/training_loop.cpp \
            engine/pytorch/agent/CMakeLists.txt; do
  check "native wheel changes build both platforms: $path" \
    "$path" '[.wheels, .native_wheels]' '[true,true]' \
    "$ROOT/build/ci/deployables.json"
done

check "service-only changes build no wheels" \
  'driver/server/src/main/kotlin/Main.kt' '[.wheels, .native_wheels]' '[false,false]'


check "native skips prose" 'docs/tasks/README.md' '.native_needed' 'false'
check "native runs for SDK-only inputs" 'script/ci/native-bridge.py' '[.build_needed,.sdk_needed,.native_needed]' '[false,true,true]'
check "native runs for build-only inputs" 'tool/build.gradle.kts' '[.build_needed,.tests_needed,.native_needed]' '[true,false,true]'
check "native runs for preparation action" '.github/actions/prepare-native/action.yaml' '.native_needed' 'true'

echo "all affected.sh tests passed"
