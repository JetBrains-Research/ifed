#!/usr/bin/env bash
#
# Structural tests for the CI/CD job gates. A false `if:` reads as `skipped`, not `failure`, so
# failure stops propagating unless every gate names the job it depends on.
#
# Usage:
#   workflow-gates.test.sh
#
set -euo pipefail

SCRIPT_DIR=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$SCRIPT_DIR/../.." && pwd)
CI="$ROOT/.github/workflows/ci.yaml"
CD="$ROOT/.github/workflows/cd.yaml"
MAVEN_SDK="$ROOT/.github/workflows/release-agent-sdk-maven.yaml"

if ! command -v jq > /dev/null 2>&1; then
  echo "jq not found: this test cannot verify the workflow gates (brew install jq)" >&2
  exit 1
fi
if ! command -v yq > /dev/null 2>&1; then
  echo "yq not found: this test parses the workflows with mikefarah yq v4 (brew install yq)" >&2
  exit 1
fi
if ! printf 'a: 1\n' | yq -o=json '.' > /dev/null 2>&1; then
  echo "yq -o=json failed: this test needs mikefarah yq v4, not the python yq wrapper" >&2
  exit 1
fi

TMP_DIR=$(mktemp -d)
trap 'rm -rf "$TMP_DIR"' EXIT

to_json() {
  yq -o=json '.' "$1" > "$2"
}

CI_JSON="$TMP_DIR/ci.json"
CD_JSON="$TMP_DIR/cd.json"
MAVEN_SDK_JSON="$TMP_DIR/maven-sdk.json"
to_json "$CI" "$CI_JSON"
to_json "$CD" "$CD_JSON"
to_json "$MAVEN_SDK" "$MAVEN_SDK_JSON"

# ---------------------------------------------------------------------------
# jq gate algebra
# ---------------------------------------------------------------------------

# A status function (always/cancelled/success/failure) replaces GitHub's implicit success() over
# all needs: skipproof survives a skipped intermediate job, failproof does not.
cat > "$TMP_DIR/lib.jq" << 'JQ'
def norm: (. // "") | tostring | gsub("[ \t\r\n]"; "") | gsub("\""; "'");
def as_list: if type == "array" then . elif type == "string" then [.] else [] end;
def jobnames: $J | keys_unsorted;
def needs_of($n): $J[$n].needs | as_list;
def ancestors($n): [ needs_of($n)[] as $m | $m, ancestors($m)[] ] | unique;
def cond($n): $J[$n]["if"] | norm;
def relaxed($n):
  cond($n) as $c
  | ($c | contains("always()"))
    or ($c | contains("cancelled()"))
    or ($c | contains("success()"))
    or ($c | contains("failure()"));
def demands($n; $t): cond($n) | contains("needs." + $t + ".result=='success'");
def failguard($n): cond($n) | contains("!contains(needs.*.result,'failure')");
def strict($n; $m): (relaxed($n) | not) or demands($n; $m);
def skipproof($n; $t):
  needs_of($n) | any(. as $m | strict($n; $m) and ($m == $t or skipproof($m; $t)));
def failproof($n; $t):
  needs_of($n)
  | any(. as $m |
      ($m == $t and (strict($n; $m) or failguard($n)))
      or (strict($n; $m) and failproof($m; $t)));
def refs($n):
  [ ([cond($n)] + [ ($J[$n].steps // [])[] | (.["if"] // "") | norm ])[]
    | match("needs\\.([A-Za-z0-9_-]+)\\."; "g") | .captures[0].string ] | unique;
def runners($n):
  $J[$n]["runs-on"] as $r
  | if ($r | type) != "string" then []
    elif ($r | contains("${{")) then
      [ $r | match("matrix\\.([A-Za-z0-9_]+)"; "g") | .captures[0].string ] as $keys
      | ($J[$n].strategy.matrix // {}) as $m
      | [ $keys[] as $k
          | (($m.include // []) | map(.[$k]) | map(select(type == "string")) | .[]),
            (($m[$k] // []) | if type == "array" then (map(select(type == "string")) | .[]) else empty end) ]
    else [$r] end;
JQ

cat > "$TMP_DIR/prod-gate.jq" << 'JQ'
[ jobnames[] | select(startswith("promote-prod") or startswith("verify-prod")) ] as $prod
| if ($prod | length) == 0 then
    "no prod jobs found - this check would be vacuous"
  else
    $prod[] as $n
    | select(skipproof($n; "verify-stgn") | not)
    | $n + ": not gated on needs.verify-stgn.result == success, so a skipped verify-stgn promotes"
  end
JQ

cat > "$TMP_DIR/diff-base.jq" << 'JQ'
def runs($n): [ ($J[$n].steps // [])[] | (.run // "") | tostring | gsub("[ \t\r\n]+"; " ") ];
[ jobnames[] as $n | runs($n)[] | select(contains("base=$base")) ] as $bases
| if ($bases | length) == 0 then
    "no step computes a diff base - this check would be vacuous"
  else
    $bases[]
    | select(contains("gh run list") and contains("--status success") | not)
    | "the diff base is the last push, not the last deploy, so the commits of a run "
      + "GitHub displaces would deploy nowhere: " + .
  end
JQ

cat > "$TMP_DIR/examples-gate.jq" << 'JQ'
def runs($n): [ ($J[$n].steps // [])[] | (.run // "") | tostring | gsub("[ \t\r\n]+"; " ") ];
[ jobnames[] as $n | runs($n)[] | select(contains("./examples/test.sh")) ] as $suites
| if ($suites | length) == 0 then
    "no example suite run found - this check would be vacuous"
  else
    $suites[]
    | select(contains("check-examples.sh") | not)
    | "an example suite run nothing checks, so an all-skipped run reads as verified: " + .
  end
JQ

cat > "$TMP_DIR/version-gate.jq" << 'JQ'
[ jobnames[] | select(startswith("publish-") or startswith("deploy-") or startswith("promote-")) ] as $ship
| [ jobnames[] | select(startswith("verify-")) ] as $ver
| if ($ship | length) == 0 or ($ver | length) == 0 then
    "no shipping or verify jobs found - this check would be vacuous"
  else
    ($ship[] as $n
      | select(needs_of($n) | index("versions") | not)
      | $n + ": versions is missing from needs"),
    (($ship + $ver)[] as $n
      | select(skipproof($n; "versions") | not)
      | $n + ": not gated on needs.versions.result == success")
  end
JQ

cat > "$TMP_DIR/verify-observes.jq" << 'JQ'
[ jobnames[]
  | select((startswith("promote-prod") | not)
           and (startswith("verify-") | not)
           and (endswith("-ok") | not)
           and (startswith("publish-") | not)) ] as $stgn
| if ($stgn | length) == 0 then
    "no stgn-side jobs found - this check would be vacuous"
  else
    $stgn[] as $n
    | select(failproof("verify-stgn"; $n) | not)
    | "verify-stgn still runs when " + $n + " fails"
  end
JQ

cat > "$TMP_DIR/verify-lists.jq" << 'JQ'
[ jobnames[] | select(. == "stage-candidates" or . == "build-images" or startswith("deploy-stgn")) ] as $pop
| needs_of("verify-stgn") as $listed
| if ($pop | length) == 0 then
    "no publish or deploy-stgn jobs found - this check would be vacuous"
  else
    $pop[] as $n
    | select($listed | index($n) | not)
    | "verify-stgn does not list " + $n + " in needs"
  end
JQ

cat > "$TMP_DIR/always.jq" << 'JQ'
[ jobnames[] | select(endswith("-ok")) ] as $agg
| if ($agg | length) != 1 then
    "expected exactly one aggregate -ok job, found " + ($agg | tostring)
  else
    (jobnames[] as $n
      | select((cond($n) | contains("always()")) and ($agg | index($n) | not))
      | $n + ": job-level if uses always(), which cancels every gate above it"),
    ($agg[] as $a
      | select(cond($a) | contains("always()") | not)
      | $a + ": the aggregate must use always(), or a skipped job leaves the required check unreported")
  end
JQ

cat > "$TMP_DIR/aggregate.jq" << 'JQ'
[ jobnames[] | select(endswith("-ok")) ] as $agg
| if ($agg | length) != 1 then
    "expected exactly one aggregate -ok job, found " + ($agg | tostring)
  else
    $agg[0] as $a
    | needs_of($a) as $listed
    | ([ jobnames[] | select(. != $a) ] - $listed) as $missing
    | ($listed - jobnames) as $unknown
    | (select($missing | length > 0)
        | $a + " does not list " + ($missing | join(", ")) + " - the required check cannot see them"),
      (select($unknown | length > 0)
        | $a + " lists jobs that do not exist: " + ($unknown | join(", ")))
  end
JQ

# A typo queues the job until timeout instead of failing it. This proves the label is one we
# declared, not that the org provisions it - see the runners note in docs/deploy/ci-cd.md.
cat > "$TMP_DIR/runners.jq" << 'JQ'
["ubuntu-latest", "ubuntu-24.04", "ubuntu-latest-8-cores-x64", "federated-compute-macos-arm64"] as $known
| jobnames[] as $n
| runners($n) as $labels
| if ($labels | length) == 0 then
    $n + ": cannot resolve runs-on " + ($J[$n]["runs-on"] | tostring)
  else
    $labels[] as $l
    | select($known | index($l) | not)
    | $n + ": unknown runner label " + $l
  end
JQ

# A job gated on a narrow affected output skips alone; `skipped` then propagates through every
# transitive dependent with no status function, and cd-ok reads an all-skipped run as green.
cat > "$TMP_DIR/self-gated.jq" << 'JQ'
def narrow($n):
  [ cond($n) | match("needs\\.affected\\.outputs\\.([A-Za-z0-9_-]+)"; "g") | .captures[0].string ]
  | any(. != "any");
[ jobnames[] | select(narrow(.)) ] as $self
| if ($self | length) == 0 then
    "no job gates itself on a narrow affected output - this check would be vacuous"
  else
    [ jobnames[] as $n
      | select(($n | endswith("-ok") | not) and (relaxed($n) | not))
      | ancestors($n)[] as $m
      | select(($self | index($m)) != null)
      | $n + " skips whenever " + $m + " skips, so the rest of the pipeline is skipped green: "
        + "gate " + $n + " with !cancelled() instead" ] | unique | .[]
  end
JQ

# The huge tier runs once per change, in the queue - and ci-verdict.jq pardons its skip on every
# other event, so a lost gate or a lost trigger means the tier silently never runs.
cat > "$TMP_DIR/huge-queue.jq" << 'JQ'
def norm: (. // "") | tostring | gsub("[ \t\r\n]"; "") | gsub("\""; "'");
(.on // ."true") as $on
| if (.jobs["test-huge"] // null) == null then
    "no test-huge job - this check would be vacuous"
  else
    (select(($on | type) != "object" or ($on | has("merge_group") | not))
      | "the workflow declares no merge_group trigger, so test-huge never runs"),
    (select(.jobs["test-huge"]["if"] | norm | contains("github.event_name=='merge_group'") | not)
      | "test-huge is not gated on merge_group, so the huge tier also runs on every PR push")
  end
JQ

# needs.<job> in a condition that is not in `needs` is always empty, so the gate silently never holds.
cat > "$TMP_DIR/needs-refs.jq" << 'JQ'
jobnames[] as $n
| needs_of($n) as $listed
| refs($n)[] as $r
| select($listed | index($r) | not)
| $n + ": if references needs." + $r + " but does not list " + $r + " in needs"
JQ

# ---------------------------------------------------------------------------
# Harness
# ---------------------------------------------------------------------------

# q <workflow-json> <jq program file>: prints one line per violation, nothing when it holds.
q() {
  local file=$1 program=$2
  cat "$TMP_DIR/lib.jq" "$program" > "$TMP_DIR/combined.jq"
  jq -r -n --argjson J "$(jq -c '.jobs' "$file")" -f "$TMP_DIR/combined.jq"
}

check() {
  local name=$1
  shift
  local out status=0
  out=$("$@" 2>&1) || status=$?
  if [ "$status" -eq 0 ] && [ -z "$out" ]; then
    echo "PASS  $name"
  else
    echo "FAIL  $name"
    [ "$status" -eq 0 ] || echo "  assertion exited $status"
    [ -z "$out" ] || printf '%s\n' "$out" | sed 's/^/  /'
    exit 1
  fi
}

# The same assertion against a workflow mutated to reintroduce a known bug: it must complain.
check_detects() {
  local name=$1
  shift
  local out complaint
  out=$("$@" 2> "$TMP_DIR/stderr.txt") || true
  # A vacuity notice is not a detection: a mutation that empties the assertion must not pass here.
  complaint=$(grep -v -e '- this check would be vacuous$' -e '^$' <<< "$out" || true)
  if [ -n "$complaint" ]; then
    echo "PASS  $name"
  else
    echo "FAIL  $name"
    if [ -n "$out" ]; then
      echo "  the assertion went vacuous instead of detecting the bug:"
      printf '%s\n' "$out" | sed 's/^/    /'
    else
      echo "  the assertion accepted a workflow that reintroduces the bug"
    fi
    [ ! -s "$TMP_DIR/stderr.txt" ] || sed 's/^/  /' "$TMP_DIR/stderr.txt"
    exit 1
  fi
}

# id-token: write mints a token for the CD service account, so it belongs only to the jobs that
# authenticate - never workflow-wide, where jobs running downloaded examples inherit it.
assert_id_token_scope() {
  jq -r '
    def authenticates: [ (.steps // [])[] | .uses // "" ]
      | map(startswith("google-github-actions/auth")) | any;
    def token: (.permissions // {})["id-token"] // "none";
    (select(token == "write") | "workflow-level id-token: write reaches every job"),
    (.jobs | to_entries[] | .key as $n | .value
      | if (authenticates and token != "write") then
          $n + ": authenticates to GCP but declares no id-token: write"
        elif ((authenticates | not) and token == "write") then
          $n + ": holds id-token: write but never authenticates"
        else empty end)
  ' "$1"
}

assert_required_check_name() {
  # main's ruleset requires the context "CI OK"; a renamed job matches nothing and PRs merge unchecked.
  jq -r 'if .jobs["ci-ok"].name == "CI OK" then empty
         else "the required status check is named \"CI OK\"; ci-ok.name is now " +
              (.jobs["ci-ok"].name // "unset") end' "$1"
}

assert_prod_gate() { q "$1" "$TMP_DIR/prod-gate.jq"; }

assert_actions_pinned() {
  jq -r '.. | objects | .uses? // empty
    | select(startswith("./") | not)
    | select(test("^[A-Za-z0-9_.-]+/[A-Za-z0-9_./-]+@[0-9a-f]{40}$") | not)
    | "external action is not pinned to a commit: " + .' "$1"
}

assert_index_credentials_dropped() {
  jq -r '.jobs | to_entries[] | .key as $job | (.value.steps // []) as $steps
    | range(0; $steps | length) as $writer
    | select(($steps[$writer].run // "") | contains("> \"$HOME/.netrc\""))
    | select(any($steps[($writer + 1):][];
        .["if"] == "always()" and ((.run // "") | contains("rm -f \"$HOME/.netrc\""))) | not)
    | $job + ": index credentials have no unconditional cleanup after the writer"' "$1"
}

# Prod must promote the exact version stgn published, never the channel pointer - which by then
# may name something this run never verified. The call lives in the prod upgrade script now.
assert_promote_names_version() {
  local script=${2:-$ROOT/tool/prod/upgrade.sh} units
  # One line per unit - a run: block, or the script - so a wrapped argument still reads as one.
  units=$(
    {
      jq -r '.jobs[] | .steps[]? | select(.run) | .run | gsub("[ \t\r\n]+"; " ")' "$1"
      [ ! -f "$script" ] || tr '\n' ' ' < "$script"
      echo
    } | grep -F 'deploy.sh stable' || true
  )
  if [ -z "$units" ]; then
    echo "no stable promotion found - this check would be vacuous"
    return 0
  fi
  printf '%s\n' "$units" | grep -v -- '--version' | sed \
    's|^|a stable promotion that names no version, so it promotes whatever stgn points at: |' \
    || true
}

# A matrix job cannot export a job output, so the version stgn published crosses to prod as an
# artifact: break either end and prod promotes whatever the channel points at.
assert_tool_version_handoff() {
  local script=${2:-$ROOT/tool/prod/upgrade.sh} name uploaded path
  name=$(jq -r '[ .jobs["deploy-stgn"].steps[]?
                  | select((.uses // "") | startswith("actions/upload-artifact"))
                  | .with.name ] | .[0] // ""' "$1")
  if [ -z "$name" ]; then
    echo "deploy-stgn uploads no artifact - this check would be vacuous"
    return 0
  fi
  uploaded=$(jq -r --arg n "$name" '[ .jobs["deploy-stgn"].steps[]?
                  | select(.with.name == $n) | .with.path ] | .[0] // ""' "$1")
  path=$(jq -r --arg n "$name" '[ .jobs["promote-prod"].steps[]?
                  | select(((.uses // "") | startswith("actions/download-artifact"))
                           and .with.name == $n)
                  | .with.path ] | .[0] // ""' "$1")
  if [ -z "$path" ]; then
    echo "promote-prod never downloads the $name artifact, so prod promotes an unverified version"
    return 0
  fi
  [ "$uploaded" = "$path/version.txt" ] ||
    echo "deploy-stgn uploads $uploaded but promote-prod unpacks into $path"
  grep -qF "$path/version.txt" "$script" ||
    echo "$script does not read $path/version.txt, so the handoff from deploy-stgn is dead"
}
assert_version_gate() { q "$1" "$TMP_DIR/version-gate.jq"; }
assert_examples_gate() { q "$1" "$TMP_DIR/examples-gate.jq"; }
assert_diff_base() { q "$1" "$TMP_DIR/diff-base.jq"; }
assert_verify_observes_stgn() { q "$1" "$TMP_DIR/verify-observes.jq"; }
assert_verify_lists_stgn() { q "$1" "$TMP_DIR/verify-lists.jq"; }
assert_always_only_on_aggregate() { q "$1" "$TMP_DIR/always.jq"; }
assert_aggregate_lists_all() { q "$1" "$TMP_DIR/aggregate.jq"; }
assert_runner_labels() { q "$1" "$TMP_DIR/runners.jq"; }
assert_needs_refs_resolve() { q "$1" "$TMP_DIR/needs-refs.jq"; }
assert_self_gated_skips_alone() { q "$1" "$TMP_DIR/self-gated.jq"; }
assert_huge_runs_only_in_queue() { jq -r -f "$TMP_DIR/huge-queue.jq" "$1"; }
assert_huge_builds_serially() {
  jq -r '.jobs["test-huge"] as $job
    | $job.steps[] | select(.name == "Test")
    | ($job.env + (.env // {})) as $env
    | (select($env.COMPOSE_PARALLEL_LIMIT != "1") | "huge image builds must run one at a time"),
      (select($env.COMPOSE_BAKE != "false") | "huge image builds must disable Bake to honor the Compose parallel limit")' "$1"
}

# An unexported output reads as the empty string, so a job gated on one just skips - no error,
# no red check. This is how `bridge` never deployed.
cat > "$TMP_DIR/output-refs.jq" << 'JQ'
def outrefs($n):
  [ $J[$n] | tostring
    | match("needs\\.([A-Za-z0-9_-]+)\\.outputs\\.([A-Za-z0-9_-]+)"; "g")
    | {job: .captures[0].string, out: .captures[1].string} ] | unique;
[ jobnames[] as $n | outrefs($n)[] | {n: $n} + . ] as $all
| if ($all | length) == 0 then
    "no job reads needs.<job>.outputs.<name> - this check would be vacuous"
  else
    $all[] as $r
    | select((($J[$r.job].outputs // {}) | has($r.out)) | not)
    | $r.n + ": reads needs." + $r.job + ".outputs." + $r.out
      + ", which " + $r.job + " does not export"
  end
JQ
assert_output_refs_resolve() { q "$1" "$TMP_DIR/output-refs.jq"; }

# ---------------------------------------------------------------------------
# The required check's verdict
# ---------------------------------------------------------------------------

VERDICT="$SCRIPT_DIR/ci-verdict.jq"

# The green/red call for the whole PR, so run the very program ci-ok runs.
# name, event, {job: result} object - or {job: {result, outputs}} where the verdict reads an
# output - and the expected verdict lines (empty = the run passes)
check_verdict() {
  local name=$1 event=$2 results=$3 expected=$4
  local needs actual status=0
  needs=$(jq -c 'to_entries
                 | map({key: .key,
                        value: (if (.value | type) == "object" then .value
                                else {result: .value} end)})
                 | from_entries' <<< "$results")
  actual=$(jq -r --arg event "$event" -f "$VERDICT" <<< "$needs" 2>&1) || status=$?
  if [ "$status" -eq 0 ] && [ "$actual" == "$expected" ]; then
    echo "PASS  $name"
  else
    echo "FAIL  $name"
    echo "  expected: '$expected' at exit 0"
    echo "  actual:   '$actual' at exit $status"
    exit 1
  fi
}

ALL_GREEN='{"native":"success","affected":"success","versions":"success","build":"success","test":"success","test-sdk":"success","test-huge":"success"}'

# ---------------------------------------------------------------------------
# Deploy script wiring
# ---------------------------------------------------------------------------

TAB=$(printf '\t')

# name<TAB>stgn<TAB>prod for every deployable that declares a deploy script.
# CI checks out from the index, so a tracked file's index mode decides - not the local bit.
is_executable() {
  local mode
  mode=$(git -C "$ROOT" ls-files -s -- "$1" 2> /dev/null | awk '{print $1; exit}')
  if [ -n "$mode" ]; then [ "$mode" = "100755" ]; else [ -x "$ROOT/$1" ]; fi
}

manifest_rows() {
  awk '
    /^val deployables = listOf\($/ { inlist = 1; next }
    inlist && /^\)$/ { inlist = 0 }
    !inlist { next }
    /^    name = "/ { name = $0; sub(/.*name = "/, "", name); sub(/".*/, "", name) }
    /^    stgn = "/ { v = $0; sub(/.*stgn = "/, "", v); sub(/".*/, "", v); stgn[name] = v }
    /^    prod = "/ { v = $0; sub(/.*prod = "/, "", v); sub(/".*/, "", v); prod[name] = v }
    END { for (n in stgn) print n "\t" stgn[n] "\t" prod[n] }
  ' "$ROOT/build.gradle.kts" | sort
}

assert_deploy_scripts_runnable() {
  local rows
  rows=$(manifest_rows)
  if [ -z "$rows" ]; then
    echo "no deployable declares a stgn/prod script in build.gradle.kts - this check would be vacuous"
    return 0
  fi
  printf '%s\n' "$rows" | while IFS="$TAB" read -r name stgn prod; do
    if [ "$name" = "api-gate" ]; then
      for path in "$stgn" "$prod"; do
        [ ! -e "$ROOT/$path" ] || echo "$name: $path must be supplied by the private overlay"
      done
      continue
    fi
    for path in "$stgn" "$prod"; do
      if [ -z "$path" ]; then
        echo "$name: declares only one of stgn/prod"
      elif [ ! -f "$ROOT/$path" ]; then
        echo "$name: $path does not exist"
      elif ! is_executable "$path"; then
        echo "$name: $path is not executable - git add --chmod=+x $path"
      fi
    done
  done
}

assert_public_gateway_guard() {
  jq -e '
    .jobs.affected.steps as $steps
    | ($steps | map(.name)) as $names
    | ($names | index("Resolve affected deployables")) as $resolve
    | ($names | index("Reject public API gateway deployment")) as $guard
    | ($names | index("Upload deployable manifest")) as $upload
    | $resolve != null and $guard != null and $upload != null
      and $resolve < $guard and $guard < $upload
      and ($steps[$guard]["if"] | contains("steps.resolve.outputs.deploy") and contains("api-gate"))
      and ($steps[$guard].run | contains("exit 1"))
  ' "$1" > /dev/null || echo "public CD does not reject api-gate before deployment"
}

# Both stages must fan out over the set the affected job resolved: a matrix built from anything
# else ships the wrong deployables, and CD still reports green.
assert_deploy_matrix() {
  local stage
  for stage in deploy-stgn promote-prod; do
    jq -e --arg j "$stage" '(.jobs[$j].strategy.matrix.target // "")
      | tostring | contains("needs.affected.outputs.deploy")' "$1" > /dev/null ||
      echo "$stage does not build its matrix from needs.affected.outputs.deploy"
  done
}

assert_native_handoff() {
  jq -r '
    .jobs as $jobs
    | ($jobs.native.steps | map(select(.id == "prepare")) | first) as $prepare
    | ($jobs.native.steps | map(select(.name == "Upload native bridge")) | first) as $upload
    | (select($prepare.uses != "./.github/actions/prepare-native") | "native job must use shared preparation"),
      (select($jobs.native["if"] != "needs.affected.outputs.native_needed == '\''true'\''") | "native gate missing"),
      (select($upload.with.name != "native-bridge" or $upload.with["if-no-files-found"] != "error")
        | "native artifact must be required"),
      (select(($jobs["ci-ok"].needs | index("native")) == null) | "CI OK does not observe native preparation"),
      (["build", "test", "test-sdk", "test-huge"][] as $name
        | $jobs[$name] as $job
        | ($job.steps | map(select(.name == "Download native bridge")) | first) as $download
        | (select(($job.needs | index("native")) == null) | $name + ": native dependency missing"),
          (select(($job["if"] | contains("needs.native.result == '\''success'\''")) | not)
            | $name + ": native success guard missing"),
          (select($download.with.name != "native-bridge" or $download.with.path != ".ci/native")
            | $name + ": native artifact handoff missing"),
          (select(($job.env.IFED_PREBUILT_NATIVE_DIR // "" | contains(".ci/native")) | not)
            | $name + ": prepared native option missing"),
          (select($job.env.IFED_NATIVE_FINGERPRINT != "${{ needs.native.outputs.fingerprint }}")
            | $name + ": expected fingerprint missing")),
      (select(($jobs["test-sdk"].steps | map(select(.name == "Test")) | first | .run | contains("test-tokenizers")) | not)
        | "SDK job omits Rust wrapper tests"),
      (select(($jobs["test-sdk"].steps | map(select(.name == "Test")) | first | .run | contains("test-dataset-sanitizers")) | not)
        | "SDK job omits dataset sanitizer tests"),
      (select(($jobs["test-sdk"].needs | index("build")) != null) | "SDK tests depend on the JVM build"),
      (select(($jobs["test-sdk"]["if"] | contains("sdk_needed")) | not) | "SDK gate missing"),
      (select(($jobs["test-sdk"].steps | map(.name) | index("Install prepared native bridge")) == null)
        | "SDK tests do not install the prepared bridge"),
      (select(($jobs.test.steps | map(select(.name == "Download native bridge")) | first | .["if"]) != "matrix.native")
        | "tiny tier must not download native libraries")
  ' "$1"
}

assert_maven_sdk_native_handoff() {
  jq -r '
    .jobs.build.steps as $steps
    | ($steps | map(.name)) as $names
    | ($steps | map(select(.name == "Stage prepared native bridge")) | first) as $stage
    | ($steps | map(select(.name == "Build and test isolated Maven publication")) | first) as $build
    | (select(($names | index("Prepare native bridge")) == null
        or ($names | index("Stage prepared native bridge")) == null
        or ($names | index("Build and test isolated Maven publication")) == null
        or ($names | index("Prepare native bridge")) >= ($names | index("Stage prepared native bridge"))
        or ($names | index("Stage prepared native bridge")) >= ($names | index("Build and test isolated Maven publication")))
        | "Maven SDK must stage the prepared bridge between preparation and build"),
      (select(($stage.run // "" | contains("mv engine/pytorch/agent/build/native-libs .ci/native")) | not)
        | "Maven SDK must move native output to the prepared input directory"),
      (select($build.env.IFED_PREBUILT_NATIVE_DIR != "${{ github.workspace }}/.ci/native")
        | "Maven SDK prepared native input must be outside Gradle output"),
      (select($build.env.IFED_NATIVE_FINGERPRINT != "${{ steps.native.outputs.fingerprint }}")
        | "Maven SDK must verify the prepared bridge fingerprint")
  ' "$1"
}

assert_maven_sdk_sandbox_setup() {
  jq -r '
    .jobs.build.steps as $steps
    | ($steps | map(.name)) as $names
    | ($steps | map(select(.name == "Allow unprivileged user namespaces")) | first) as $setup
    | (select(($names | index("Allow unprivileged user namespaces")) == null
        or ($names | index("Build and test isolated Maven publication")) == null
        or ($names | index("Allow unprivileged user namespaces")) >= ($names | index("Build and test isolated Maven publication")))
        | "Maven SDK must allow user namespaces before sandbox tests"),
      (select(($setup.run // "" | contains("kernel.apparmor_restrict_unprivileged_userns=0")) | not)
        | "Maven SDK must disable AppArmor restriction for sandbox workers")
  ' "$1"
}

assert_native_cache() {
  jq -r '
    .runs.steps as $steps
    | ($steps | map(select(.id == "bridge-cache")) | first) as $cache
    | ($steps | map(select(.id == "identity")) | first) as $identity
    | ($steps | map(select(.name == "Build native bridge")) | first) as $build
    | ($steps | map(select(.name == "Save native bridge")) | first) as $save
    | (select($cache.with["restore-keys"] != null) | "native bridge allows stale fallback"),
      (select($cache.with.key != "native-bridge-v2-${{ steps.identity.outputs.fingerprint }}")
        | "native cache key ignores build identity"),
      (select(($identity.run // "" | contains("python3 script/ci/native-bridge.py fingerprint")) | not)
        | "native fingerprint helper missing"),
      (select($build["if"] != "steps.bridge-cache.outputs.cache-hit != '\''true'\''")
        | "native build ignores cache hit"),
      (select(($build.run // "" | contains("native-bridge.py seal")) | not) | "native manifest is not sealed"),
      (select(($steps | map(.name) | index("Verify native bridge")) == null
        or ($steps | map(.name) | index("Verify native bridge")) >= ($steps | map(.name) | index("Save native bridge")))
        | "cache is saved before artifact verification"),
      (select($save.with.key != "${{ steps.bridge-cache.outputs.cache-primary-key }}")
        | "native cache save key differs from restore key")
  ' "$1"
}

assert_native_seed() {
  jq -r '
    (select((.on.push.branches | index("main")) == null) | "native cache is not seeded on main"),
    (select(([.jobs[].steps[] | select(.uses == "./.github/actions/prepare-native")] | length) != 1)
      | "main cache must use shared native preparation")
  ' "$1"
}

assert_wheel_tests() {
  jq -r '
    def norm: (. // "") | gsub("[ \t\r\n]"; "") | gsub("\""; "\u0027");
    .jobs["test-wheels"] as $job
    | ($job.steps | map(select(.run == "make -C engine/pytorch/python test-wheels"))) as $tests
    | (select(($tests | length) != 1) | "installed wheel test is missing"),
      (select($tests[0]["continue-on-error"] != null or $tests[0]["if"] != null)
        | "wheel check must run and propagate failure"),
      (select(($job.strategy.matrix.include | map(.platform) | sort) != ["Linux", "macOS"])
        | "installed wheels must be tested on macOS and Linux"),
      (select(($job["if"] | contains("!cancelled()")) | not)
        | "skipped native builds must not skip pure wheel tests"),
      (select(($tests[0].env.IFED_TEST_PUBLISHED_AGENT // "" | contains("native_wheels")) | not)
        | "pure wheel tests must select the published ABI"),
      (["wheels-pure", "wheels-macos", "wheels-linux"][] as $name
        | select(($job.needs | index($name)) == null)
        | "test-wheels does not depend on " + $name),
      (select((.jobs["publish-libs"].needs | index("test-wheels")) == null)
        | "publish-libs does not depend on test-wheels"),
      (select((.jobs["publish-libs"]["if"] | norm
        | contains("needs.test-wheels.result==\u0027success\u0027")) | not)
        | "publishing wheels requires successful installed wheel tests")
  ' "$1"
}

assert_native_wheel_gates() {
  jq -r '
    .jobs as $jobs
    | (["wheels-macos", "wheels-linux"][] as $name
        | select($jobs[$name]["if"] != "needs.affected.outputs.native_wheels == \u0027true\u0027")
        | $name + ": native build must use the native wheel gate"),
      (select(([ $jobs[].steps[]? | .run // empty
        | select(contains("make -C engine/pytorch/python") and contains("wheels-pure")) ] | length) != 1)
        | "pure wheels must be built only once"),
      (select($jobs["wheels-pure"]["if"] != "needs.affected.outputs.wheels == \u0027true\u0027")
        | "pure wheel build must run for every wheel release")
  ' "$1"
}

assert_publish_artifacts() {
  jq -r '
    .jobs["publish-libs"] as $publish
    | .jobs["build-agent-sdk"] as $build
    | ($publish.steps | map(.name)) as $steps
    | ($publish.steps | map(select(.name == "Publish the agent SDK")) | first) as $upload
    | (select(($publish.needs | index("build-agent-sdk")) == null)
        | "publication must depend on the SDK build"),
      (select(($publish["if"] | contains("needs.build-agent-sdk.result ==")) | not)
        | "publication must require a successful SDK build"),
      (select($upload.run != "./script/ci/publish-agent-sdk.sh")
        | "SDK publication must use the artifact-only publisher"),
      (select(($steps | index("Download agent SDK artifacts")) == null
        or ($steps | index("Download agent SDK artifacts")) >= ($steps | index("Publish the agent SDK")))
        | "SDK artifacts must be downloaded before publication"),
      (select(([ $build.steps[]? | .with.name // empty ] | index("agent-sdk")) == null)
        | "SDK build must upload the agent-sdk artifact"),
      (select(([ $publish.steps[]? | select(.name == "Download agent SDK artifacts") | .with.name ] | first) != "agent-sdk")
        | "SDK publication must download the matching artifact"),
      (select(([ $publish.steps[]? | .run // empty | select(test("gradlew|agent/deploy.sh")) ] | length) != 0)
        | "publication must not invoke a build directly")
  ' "$1"
}

assert_step_scripts_runnable() {
  local scripts
  scripts=$(jq -r '.jobs[].steps[]? | .run // empty' "$@" \
    | grep -oE '\./[A-Za-z0-9_./-]+\.sh' | sort -u || true)
  if [ -z "$scripts" ]; then
    echo "no repo script is invoked by any run: step - this check would be vacuous"
    return 0
  fi
  printf '%s\n' "$scripts" | while IFS= read -r path; do
    if [ ! -f "$ROOT/${path#./}" ]; then
      echo "$path is invoked by a workflow step but does not exist"
    elif ! is_executable "${path#./}"; then
      echo "$path is invoked by a workflow step but is not executable - git add --chmod=+x ${path#./}"
    fi
  done
}

assert_session_key_gate() {
  jq -r '
    [.jobs.affected.steps[] | select(.name == "Session key deployment self-test")] as $steps
    | if ($steps | length) != 1 then
        "expected exactly one session key deployment self-test"
      elif $steps[0]["if"] != "steps.resolve.outputs.session_key_test_needed == \u0027true\u0027" then
        "the session key deployment self-test must use the affected-path gate"
      else empty end
  ' "$1"
}

# ---------------------------------------------------------------------------
# Cases
# ---------------------------------------------------------------------------

check "every prod job is gated on verify-stgn success" assert_prod_gate "$CD_JSON"
for workflow in "$ROOT"/.github/workflows/*.{yaml,yml} "$ROOT"/.github/actions/*/action.{yaml,yml}; do
  [[ -f "$workflow" ]] || continue
  to_json "$workflow" "$TMP_DIR/actions.json"
  check "external actions are pinned: ${workflow#$ROOT/}" assert_actions_pinned "$TMP_DIR/actions.json"
done
jq '.jobs.versions.steps[0].uses = "actions/checkout@v4"' \
  "$CI_JSON" > "$TMP_DIR/mutable-action.json"
check_detects "mutable action tags are detected" assert_actions_pinned "$TMP_DIR/mutable-action.json"
check "ci: every index credential writer cleans up" assert_index_credentials_dropped "$CI_JSON"
check "cd: every index credential writer cleans up" assert_index_credentials_dropped "$CD_JSON"
jq '.jobs.versions.steps |= map(select(.name != "Drop index credentials"))' \
  "$CI_JSON" > "$TMP_DIR/credentials-not-dropped.json"
check_detects "missing credential cleanup is detected" \
  assert_index_credentials_dropped "$TMP_DIR/credentials-not-dropped.json"
jq '(.jobs.versions.steps[] | select(.name == "Drop index credentials") | .["if"]) = "success()"' \
  "$CD_JSON" > "$TMP_DIR/credentials-success-only.json"
check_detects "success-only credential cleanup is detected" \
  assert_index_credentials_dropped "$TMP_DIR/credentials-success-only.json"
check "every shipping job is gated on the version check" assert_version_gate "$CD_JSON"
check "verify-stgn observes a failure of every stgn job" assert_verify_observes_stgn "$CD_JSON"
check "verify-stgn lists the candidate and deploy jobs in needs" assert_verify_lists_stgn "$CD_JSON"

check "cd: a stable promotion names the version it promotes" \
  assert_promote_names_version "$CD_JSON"
check "cd: every example suite run is checked for an all-skipped run" \
  assert_examples_gate "$CD_JSON"
check "cd: the diff base is the last deployed commit, not the last push" \
  assert_diff_base "$CD_JSON"
check "cd: always() only on the aggregate job" assert_always_only_on_aggregate "$CD_JSON"
check "ci: always() only on the aggregate job" assert_always_only_on_aggregate "$CI_JSON"
check "cd: the aggregate job lists every other job" assert_aggregate_lists_all "$CD_JSON"
check "ci: the aggregate job lists every other job" assert_aggregate_lists_all "$CI_JSON"
check "cd: id-token is held only by the jobs that authenticate" \
  assert_id_token_scope "$CD_JSON"
check "ci: no job holds id-token" assert_id_token_scope "$CI_JSON"
check "ci: ci-ok still carries the name main's ruleset requires" \
  assert_required_check_name "$CI_JSON"
check "cd: every runner label is one we declared" assert_runner_labels "$CD_JSON"
check "cd: every needs.<job>.outputs.<name> a job reads is exported" \
  assert_output_refs_resolve "$CD_JSON"
check "ci: every needs.<job>.outputs.<name> a job reads is exported" \
  assert_output_refs_resolve "$CI_JSON"
check "ci: every runner label is one we declared" assert_runner_labels "$CI_JSON"
check "cd: every needs reference in a condition is declared" assert_needs_refs_resolve "$CD_JSON"
check "ci: every needs reference in a condition is declared" assert_needs_refs_resolve "$CI_JSON"
check "cd: a self-gated job never skips its dependents" assert_self_gated_skips_alone "$CD_JSON"
check "ci: a self-gated job never skips its dependents" assert_self_gated_skips_alone "$CI_JSON"
check "ci: the huge tier runs only in the merge queue" assert_huge_runs_only_in_queue "$CI_JSON"
check "ci: the huge tier builds images serially" assert_huge_builds_serially "$CI_JSON"
check "ci: consumers share the prepared native bridge" assert_native_handoff "$CI_JSON"
check "maven sdk: prepared native bridge is outside Gradle output" \
  assert_maven_sdk_native_handoff "$MAVEN_SDK_JSON"
check "maven sdk: sandbox workers can use user namespaces" \
  assert_maven_sdk_sandbox_setup "$MAVEN_SDK_JSON"
check "ci: session key rendering is gated by its inputs" assert_session_key_gate "$CI_JSON"
jq '(.jobs.affected.steps[] | select(.name == "Session key deployment self-test")) |= del(.["if"])' \
  "$CI_JSON" > "$TMP_DIR/ungated-session-key.json"
check_detects "regression: session key rendering runs for unrelated changes" \
  assert_session_key_gate "$TMP_DIR/ungated-session-key.json"
NATIVE_JSON="$TMP_DIR/native.json"
SEED_JSON="$TMP_DIR/native-seed.json"
to_json "$ROOT/.github/actions/prepare-native/action.yaml" "$NATIVE_JSON"
to_json "$ROOT/.github/workflows/native-cache.yaml" "$SEED_JSON"
check "ci: native preparation reuses only an exact cache match" assert_native_cache "$NATIVE_JSON"
check "ci: main seeds the shared native cache" assert_native_seed "$SEED_JSON"
check "cd: installed wheel checks gate publication" assert_wheel_tests "$CD_JSON"
check "cd: SDK releases do not build native wheels" assert_native_wheel_gates "$CD_JSON"
check "cd: publishing consumes prebuilt SDK artifacts" assert_publish_artifacts "$CD_JSON"

check "public deploy scripts exist, with gateway supplied privately" assert_deploy_scripts_runnable
check "public CD rejects gateway before shipping" assert_public_gateway_guard "$CD_JSON"
check "both deploy stages fan out over the resolved deploy set" \
  assert_deploy_matrix "$CD_JSON"
check "cd: the version stgn published is what prod promotes" \
  assert_tool_version_handoff "$CD_JSON"
check "every script a step invokes exists and is executable" \
  assert_step_scripts_runnable "$CI_JSON" "$CD_JSON"

check_verdict "a queue run where everything succeeded passes" merge_group "$ALL_GREEN" ''

check_verdict "a PR skipping test-huge passes" pull_request \
  "$(jq -c '.["test-huge"] = "skipped"' <<< "$ALL_GREEN")" ''

check_verdict "a PR that disables the gates does not pass" pull_request \
  "$(jq -c '.versions = "skipped" | .build = "skipped" | .test = "skipped" | .["test-huge"] = "skipped"' <<< "$ALL_GREEN")" \
  'versions (skipped)
build (skipped)
test (skipped)'

check_verdict "test-huge skipped in the queue does not pass" merge_group \
  "$(jq -c '.["test-huge"] = "skipped"' <<< "$ALL_GREEN")" 'test-huge (skipped)'

WAIVED_HUGE=$(jq -c '.affected = {"result":"success","outputs":{"huge_needed":"true","huge_enabled":"false"}} | .["test-huge"] = "skipped"' <<< "$ALL_GREEN")
check_verdict "the temporary waiver permits only a skipped huge tier" merge_group "$WAIVED_HUGE" ''
check_verdict "a failed huge tier still blocks CI during the waiver" merge_group \
  "$(jq -c '.["test-huge"] = "failure"' <<< "$WAIVED_HUGE")" 'test-huge (failure)'

check_verdict "a PR cannot skip anything but test-huge" pull_request \
  "$(jq -c '.versions = "skipped"' <<< "$ALL_GREEN")" 'versions (skipped)'

check_verdict "a failure does not pass" merge_group \
  "$(jq -c '.test = "failure"' <<< "$ALL_GREEN")" 'test (failure)'

check_verdict "a cancelled job does not pass" merge_group \
  "$(jq -c '.build = "cancelled"' <<< "$ALL_GREEN")" 'build (cancelled)'

check_verdict "a PR that failed test-huge does not pass" pull_request \
  "$(jq -c '.["test-huge"] = "failure"' <<< "$ALL_GREEN")" 'test-huge (failure)'

# Every flag false: no changed path reaches any job, so all three skip and the run still passes.
UNTESTED='{"affected":{"result":"success","outputs":{"build_needed":"false","tests_needed":"false","huge_needed":"false","sdk_needed":"false","native_needed":"false"}},
           "native":"skipped","versions":"success","build":"skipped","test":"skipped","test-sdk":"skipped","test-huge":"skipped"}'

check_verdict "a docs-only run skipping every tier passes" merge_group "$UNTESTED" ''

check_verdict "the pardon covers the tiers only, not the version check" merge_group \
  "$(jq -c '.versions = "skipped"' <<< "$UNTESTED")" 'versions (skipped)'

check_verdict "the pardon covers a skip only, not a failure" merge_group \
  "$(jq -c '.build = "failure"' <<< "$UNTESTED")" 'build (failure)'

check_verdict "a tier that skips while tests were needed does not pass" merge_group \
  "$(jq -c '.affected.outputs |= (.native_needed = "true" | .build_needed = "true" | .tests_needed = "true" | .huge_needed = "true")' <<< "$UNTESTED")" \
  'native (skipped)
build (skipped)
test (skipped)
test-huge (skipped)'

check_verdict "SDK failure blocks a PR" pull_request \
  "$(jq -c '.["test-sdk"] = "failure"' <<< "$ALL_GREEN")" 'test-sdk (failure)'
check_verdict "SDK cancellation blocks a PR" pull_request \
  "$(jq -c '.["test-sdk"] = "cancelled"' <<< "$ALL_GREEN")" 'test-sdk (cancelled)'
check_verdict "a required SDK job cannot skip" pull_request \
  "$(jq -c '.affected.outputs.sdk_needed = "true" | .affected.outputs.native_needed = "true" | .native = "success"' <<< "$UNTESTED")" 'test-sdk (skipped)'
check_verdict "SDK-only CI changes can pass without a JVM build" pull_request \
  "$(jq -c '.affected.outputs.sdk_needed = "true" | .affected.outputs.native_needed = "true" | .native = "success" | .["test-sdk"] = "success"' <<< "$UNTESTED")" ''

# Each flag pardons its own job and no other: a build-machinery change owes `build` and no tier.
BUILD_ONLY=$(jq -c '.affected.outputs |= (.native_needed = "true" | .build_needed = "true") | .native = "success" | .build = "success"' <<< "$UNTESTED")

check_verdict "a build-only run that ran the build and skipped the tiers passes" merge_group \
  "$BUILD_ONLY" ''

check_verdict "a build-only run that skipped the build does not pass" merge_group \
  "$(jq -c '.build = "skipped"' <<< "$BUILD_ONLY")" 'build (skipped)'

# A compose change owes the docker tier and still no JVM tier.
COMPOSE_ONLY=$(jq -c '.affected.outputs |= (.huge_needed = "true") | .["test-huge"] = "success"' <<< "$BUILD_ONLY")

check_verdict "a compose-only run that ran the docker tier passes" merge_group \
  "$COMPOSE_ONLY" ''

check_verdict "a compose-only run that skipped the docker tier does not pass" merge_group \
  "$(jq -c '.["test-huge"] = "skipped"' <<< "$COMPOSE_ONLY")" 'test-huge (skipped)'

check_verdict "native failure blocks CI" pull_request \
  "$(jq -c '.native = "failure"' <<< "$ALL_GREEN")" 'native (failure)'
check_verdict "native cancellation blocks CI" pull_request \
  "$(jq -c '.native = "cancelled"' <<< "$ALL_GREEN")" 'native (cancelled)'
check_verdict "unexpected native skip blocks CI" pull_request \
  "$(jq -c '.native = "skipped"' <<< "$ALL_GREEN")" 'native (skipped)'
check_verdict "SDK-only changes still require native preparation" pull_request \
  "$(jq -c '.affected.outputs.native_needed = "true" | .affected.outputs.sdk_needed = "true" | .["test-sdk"] = "success"' <<< "$UNTESTED")" 'native (skipped)'
check_verdict "SDK-only changes allow the JVM build to skip" pull_request \
  "$(jq -c '.affected.outputs.native_needed = "true" | .affected.outputs.sdk_needed = "true" | .native = "success" | .["test-sdk"] = "success"' <<< "$UNTESTED")" ''

# ---------------------------------------------------------------------------
# Negative controls: every assertion must reject the bug it exists for.
# ---------------------------------------------------------------------------

# mutate <name> <yq program> [yaml] [json]: a mutated copy in the temp dir, never the real file.
mutate() {
  local name=$1 program=$2 src=${3:-$CD} ref=${4:-$CD_JSON} before after
  yq "$program" "$src" > "$TMP_DIR/$name.yaml"
  to_json "$TMP_DIR/$name.yaml" "$TMP_DIR/$name.json"
  if cmp -s "$TMP_DIR/$name.json" "$ref"; then
    echo "mutation $name changed nothing - the negative control would prove nothing" >&2
    return 1
  fi
  before=$(jq -r '.jobs | length' "$ref")
  after=$(jq -r '.jobs | length' "$TMP_DIR/$name.json")
  if [ "$before" != "$after" ]; then
    echo "mutation $name changed the job set - it names a job that does not exist" >&2
    return 1
  fi
  echo "$TMP_DIR/$name.json"
}

# Round 1: the prod gate trusts !contains(...failure), which a skipped verify-stgn satisfies.
export ROUND1_IF="!cancelled() && !contains(needs.*.result, 'failure') && needs.affected.outputs.any == 'true'"
ROUND1=$(mutate round1 '.jobs["promote-prod"]["if"] = strenv(ROUND1_IF)')
check_detects "regression: a prod job promoting on a skipped verify-stgn" assert_prod_gate "$ROUND1"

# Round 2: verify-stgn does not list stage-candidates, so a failed candidate is unobserved.
export ROUND2_IF="!cancelled() && needs.versions.result == 'success' && !contains(needs.*.result, 'failure') && !contains(needs.*.result, 'cancelled') && needs.affected.outputs.any == 'true'"
ROUND2=$(mutate round2 '.jobs["verify-stgn"].needs |= map(select(. != "stage-candidates")) | .jobs["verify-stgn"]["if"] = strenv(ROUND2_IF)')
check_detects "regression: verify-stgn missing stage-candidates from needs" \
  assert_verify_lists_stgn "$ROUND2"
check_detects "regression: verify-stgn blind to a failed candidate job" \
  assert_verify_observes_stgn "$ROUND2"

NO_VERSIONS=$(mutate no-versions '.jobs["publish-libs"].needs |= map(select(. != "versions"))')
check_detects "regression: a shipping job publishing without the version gate" \
  assert_version_gate "$NO_VERSIONS"

sed 's/--version [^ ]*//' "$ROOT/tool/prod/upgrade.sh" > "$TMP_DIR/no-promote-version.sh"
check_detects "regression: a stable promotion dereferencing the stgn pointer" \
  assert_promote_names_version "$CD_JSON" "$TMP_DIR/no-promote-version.sh"

NO_HANDOFF=$(mutate no-handoff \
  '.jobs["promote-prod"].steps |= map(select(.with.name != "tool-version"))')
check_detects "regression: prod promoting a version deploy-stgn never handed it" \
  assert_tool_version_handoff "$NO_HANDOFF"

ALWAYS=$(mutate always '.jobs["verify-stgn"]["if"] = "always()"')
export UNCHECKED_RUN='./examples/test.sh stgn 2>&1 | tee "$RUNNER_TEMP/examples-stgn.log"'
UNCHECKED_EXAMPLES=$(mutate unchecked-examples \
  '(.jobs["verify-stgn"].steps[] | select(.name == "Run the example suite against stgn") | .run) = strenv(UNCHECKED_RUN)')
check_detects "regression: an example suite run with nothing checking its summary" \
  assert_examples_gate "$UNCHECKED_EXAMPLES"

export PUSH_BASE='base="${{ github.event.before }}"
echo "base=$base" >> "$GITHUB_OUTPUT"'
PER_PUSH_BASE=$(mutate per-push-base \
  '(.jobs.affected.steps[] | select(.id == "context") | .run) = strenv(PUSH_BASE)')
check_detects "regression: a diff base that only spans the pushed commits" \
  assert_diff_base "$PER_PUSH_BASE"

check_detects "regression: always() on a gated job" assert_always_only_on_aggregate "$ALWAYS"

UNLISTED=$(mutate unlisted '.jobs["cd-ok"].needs |= map(select(. != "verify-prod"))')
check_detects "regression: a job missing from the aggregate" assert_aggregate_lists_all "$UNLISTED"

BAD_RUNNER=$(mutate bad-runner '.jobs["publish-libs"]["runs-on"] = "ubuntu-24.04-16core"')
check_detects "regression: a runner label we never declared" assert_runner_labels "$BAD_RUNNER"

DROPPED_OUT=$(mutate dropped-output 'del(.jobs.affected.outputs.bridge)')
check_detects "regression: an output the bridge jobs gate on is no longer exported" \
  assert_output_refs_resolve "$DROPPED_OUT"

export STRICT_LIBS="needs.affected.outputs.any == 'true'"
SKIP_CHAIN=$(mutate skip-chain '.jobs["publish-libs"]["if"] = strenv(STRICT_LIBS)')
check_detects "regression: a self-gated build job skipping the whole publish chain" \
  assert_self_gated_skips_alone "$SKIP_CHAIN"

export BARE_DEPLOY="needs.affected.outputs.deploy != '[]'"
SKIP_HOP=$(mutate skip-hop '.jobs["deploy-stgn"]["if"] = strenv(BARE_DEPLOY)')
check_detects "regression: a bare gate two hops below a skippable job" \
  assert_self_gated_skips_alone "$SKIP_HOP"

export STALE_MATRIX='${{ fromJSON(needs.affected.outputs.libs) }}'
OFF_MATRIX=$(mutate off-matrix \
  '.jobs["promote-prod"].strategy.matrix.target = strenv(STALE_MATRIX)')
check_detects "regression: a deploy stage fanning out over the wrong set" \
  assert_deploy_matrix "$OFF_MATRIX"

WIDE_TOKEN=$(mutate wide-id-token '.permissions["id-token"] = "write"')
check_detects "regression: id-token granted workflow-wide" assert_id_token_scope "$WIDE_TOKEN"

UNSCOPED_TOKEN=$(mutate unscoped-id-token '.jobs["verify-stgn"].permissions["id-token"] = "write"')
check_detects "regression: id-token on a job that never authenticates" \
  assert_id_token_scope "$UNSCOPED_TOKEN"

export PER_PUSH_HUGE="needs.affected.outputs.fork != 'true'"
PER_PUSH_HUGE_JSON=$(mutate per-push-huge '.jobs["test-huge"]["if"] = strenv(PER_PUSH_HUGE)' "$CI" "$CI_JSON")
check_detects "regression: the huge tier running on every PR push" \
  assert_huge_runs_only_in_queue "$PER_PUSH_HUGE_JSON"

NO_QUEUE=$(mutate no-queue 'del(.on.merge_group)' "$CI" "$CI_JSON")
check_detects "regression: the merge queue trigger dropped, so the huge tier never runs" \
  assert_huge_runs_only_in_queue "$NO_QUEUE"

UNLIMITED_BUILDS=$(mutate unlimited-builds 'del(.jobs["test-huge"].env.COMPOSE_PARALLEL_LIMIT)' "$CI" "$CI_JSON")
check_detects "regression: huge image builds have no concurrency limit" \
  assert_huge_builds_serially "$UNLIMITED_BUILDS"
BAKE_BUILDS=$(mutate bake-builds '.jobs["test-huge"].env.COMPOSE_BAKE = "true"' "$CI" "$CI_JSON")
check_detects "regression: Bake bypasses the Compose concurrency limit" \
  assert_huge_builds_serially "$BAKE_BUILDS"
OVERRIDDEN_BUILDS=$(mutate overridden-builds '(.jobs["test-huge"].steps[] | select(.name == "Test")).env.COMPOSE_PARALLEL_LIMIT = "-1"' "$CI" "$CI_JSON")
check_detects "regression: the test step overrides the image build limit" \
  assert_huge_builds_serially "$OVERRIDDEN_BUILDS"

export BARE_TIER="needs.affected.outputs.tests_needed == 'true'"
BARE_TEST=$(mutate bare-test '.jobs["test"]["if"] = strenv(BARE_TIER)' "$CI" "$CI_JSON")
check_detects "regression: a tier gated below a job that skips with the tiers" \
  assert_self_gated_skips_alone "$BARE_TEST"

RENAMED_CHECK=$(mutate renamed-check '.jobs["ci-ok"].name = "CI"' "$CI" "$CI_JSON")
check_detects "regression: ci-ok renamed out from under main's ruleset" \
  assert_required_check_name "$RENAMED_CHECK"

NATIVE_REBUILD=$(mutate native-rebuild '(.runs.steps[] | select(.name == "Build native bridge")).if = "true"' "$ROOT/.github/actions/prepare-native/action.yaml" "$NATIVE_JSON")
check_detects "regression: native rebuild on cache hits" assert_native_cache "$NATIVE_REBUILD"
NATIVE_STALE=$(mutate native-stale '(.runs.steps[] | select(.id == "bridge-cache")).with["restore-keys"] = "native-bridge-"' "$ROOT/.github/actions/prepare-native/action.yaml" "$NATIVE_JSON")
check_detects "regression: stale native fallback" assert_native_cache "$NATIVE_STALE"
NATIVE_KEY=$(mutate native-key '(.runs.steps[] | select(.id == "bridge-cache")).with.key = "fixed"' "$ROOT/.github/actions/prepare-native/action.yaml" "$NATIVE_JSON")
check_detects "regression: native cache ignores inputs" assert_native_cache "$NATIVE_KEY"
NO_NATIVE=$(mutate no-native '.jobs.build.needs |= map(select(. != "native"))' "$CI" "$CI_JSON")
check_detects "regression: build omits native dependency" assert_native_handoff "$NO_NATIVE"
NO_DOWNLOAD=$(mutate no-native-download '.jobs["test-sdk"].steps |= map(select(.name != "Download native bridge"))' "$CI" "$CI_JSON")
check_detects "regression: SDK omits native artifact download" assert_native_handoff "$NO_DOWNLOAD"
NO_FINGERPRINT=$(mutate no-native-fingerprint 'del(.jobs["test-huge"].env.IFED_NATIVE_FINGERPRINT)' "$CI" "$CI_JSON")
check_detects "regression: huge host build does not validate native identity" assert_native_handoff "$NO_FINGERPRINT"
MAVEN_SDK_OUTPUT=$(mutate maven-sdk-output '(.jobs.build.steps[] | select(.name == "Build and test isolated Maven publication")).env.IFED_PREBUILT_NATIVE_DIR = "${{ github.workspace }}/engine/pytorch/agent/build/native-libs"' "$MAVEN_SDK" "$MAVEN_SDK_JSON")
check_detects "regression: Maven SDK reads prepared bridge from Gradle output" \
  assert_maven_sdk_native_handoff "$MAVEN_SDK_OUTPUT"
MAVEN_SDK_UNSTAGED=$(mutate maven-sdk-unstaged '.jobs.build.steps |= map(select(.name != "Stage prepared native bridge"))' "$MAVEN_SDK" "$MAVEN_SDK_JSON")
check_detects "regression: Maven SDK skips prepared bridge staging" \
  assert_maven_sdk_native_handoff "$MAVEN_SDK_UNSTAGED"
MAVEN_SDK_CONFINED=$(mutate maven-sdk-confined '.jobs.build.steps |= map(select(.name != "Allow unprivileged user namespaces"))' "$MAVEN_SDK" "$MAVEN_SDK_JSON")
check_detects "regression: Maven SDK sandbox workers remain confined" \
  assert_maven_sdk_sandbox_setup "$MAVEN_SDK_CONFINED"
NO_SEED=$(mutate no-native-seed '.on.push.branches = ["other"]' "$ROOT/.github/workflows/native-cache.yaml" "$SEED_JSON")
check_detects "regression: no default-branch native cache" assert_native_seed "$NO_SEED"

NO_WHEEL_TEST=$(mutate no-wheel-test '.jobs["test-wheels"].steps |= map(select(.name != "Test installed wheels on the host platform"))')
check_detects "regression: wheels publish without testing" assert_wheel_tests "$NO_WHEEL_TEST"
IGNORED_WHEEL_TEST=$(mutate ignored-wheel-test '(.jobs["test-wheels"].steps[] | select(.name == "Test installed wheels on the host platform"))["continue-on-error"] = true')
check_detects "regression: wheel test failure is ignored" assert_wheel_tests "$IGNORED_WHEEL_TEST"
SKIPPED_WHEEL_TEST=$(mutate skipped-wheel-test '.jobs["test-wheels"]["if"] = "needs.affected.outputs.wheels == true"')
check_detects "regression: skipped native builds skip compatibility tests" assert_wheel_tests "$SKIPPED_WHEEL_TEST"
NO_WHEEL_GATE=$(mutate no-wheel-gate '.jobs["publish-libs"]["if"] = "!cancelled()"')
check_detects "regression: skipped wheel tests allow publication" assert_wheel_tests "$NO_WHEEL_GATE"
ALL_NATIVE_WHEELS=$(mutate all-native-wheels '.jobs["wheels-macos"]["if"] = .jobs["wheels-pure"]["if"]')
check_detects "regression: SDK changes rebuild native wheels" assert_native_wheel_gates "$ALL_NATIVE_WHEELS"
REBUILD_SDK=$(mutate rebuild-sdk '(.jobs["publish-libs"].steps[] | select(.name == "Publish the agent SDK")).run = "./agent/deploy.sh"')
check_detects "regression: publishing rebuilds the SDK" assert_publish_artifacts "$REBUILD_SDK"
NO_SDK_ARTIFACT=$(mutate no-sdk-artifact '.jobs["publish-libs"].steps |= map(select(.name != "Download agent SDK artifacts"))')
check_detects "regression: publishing does not download SDK artifacts" assert_publish_artifacts "$NO_SDK_ARTIFACT"

assert_candidate_publication() {
  jq -r '
    .jobs as $j
    | (select(($j["publish-libs"].needs | index("verify-stgn")) == null)
       | "publication does not depend on staging verification"),
      (select(($j["publish-libs"]["if"] | contains("needs.verify-stgn.result == \u0027success\u0027")) | not)
       | "publication allows skipped staging verification"),
      (select(($j["promote-prod"].needs | index("publish-libs")) == null)
       | "production promotion ignores publication failures"),
      (select(($j["promote-prod"]["if"] | contains("needs.publish-libs.result == \u0027success\u0027")) | not)
       | "production promotion allows skipped publication"),
      (["bridge-macos", "bridge-linux"][] as $n
       | select(($j[$n].steps | any(.env.IFED_BRIDGE_OUTPUT_DIR != null)) | not)
       | $n + ": bridge build publishes before verification"),
      (["stage-candidates", "build-images", "deploy-stgn", "promote-prod"][] as $n
       | (if ($n == "stage-candidates" or $n == "build-images") then "artifacts"
          elif $n == "deploy-stgn" then "staging" else "production" end) as $env
       | select($j[$n].environment != $env)
       | $n + ": wrong credential environment"),
      (select($j["publish-libs"].environment != "publishing")
       | "library upload credentials are not isolated"),
      (select(($j["build-images"].env.CLOUDSDK_CORE_ACCOUNT | contains("GCP_ARTIFACTS_SERVICE_ACCOUNT_EMAIL")) | not)
       | "image build has a deployment identity"),
      (select(($j["deploy-stgn"].env.CLOUDSDK_CORE_ACCOUNT | contains("GCP_STAGING_SERVICE_ACCOUNT_EMAIL")) | not)
       | "staging uses a shared identity"),
      (select(($j["promote-prod"].env.CLOUDSDK_CORE_ACCOUNT | contains("GCP_PRODUCTION_SERVICE_ACCOUNT_EMAIL")) | not)
       | "production uses a shared identity"),
      (select(($j["deploy-stgn"].steps | any(.env.IFED_REQUIRE_PREBUILT_IMAGE == "1")) | not)
       | "deployment may build images with cluster credentials")' "$1"
}
check "cd: candidates are verified before isolated publication" assert_candidate_publication "$CD_JSON"
EARLY_PUBLISH=$(mutate early-publish '.jobs["publish-libs"].needs |= map(select(. != "verify-stgn"))')
check_detects "regression: publication precedes staging verification" assert_candidate_publication "$EARLY_PUBLISH"
SKIPPED_VERIFY=$(mutate skipped-verify '.jobs["publish-libs"]["if"] = "!cancelled()"')
check_detects "regression: skipped staging verification publishes" assert_candidate_publication "$SKIPPED_VERIFY"
SHARED_IDENTITY=$(mutate shared-identity '.jobs["build-images"].env.CLOUDSDK_CORE_ACCOUNT = "shared"')
check_detects "regression: builds use a cluster identity" assert_candidate_publication "$SHARED_IDENTITY"
WIDE_PUBLISH=$(mutate wide-publish '.jobs["publish-libs"].environment = "staging"')
check_detects "regression: staging can read library upload credentials" assert_candidate_publication "$WIDE_PUBLISH"

assert_read_only_index() {
  jq -r '.jobs | to_entries[] | select(.key != "publish-libs")
    | select(.value | tostring | contains("secrets.UV_PUBLISH_"))
    | .key + ": package download uses upload credentials"' "$1"
}
check "ci: package downloads use read-only credentials" assert_read_only_index "$CI_JSON"
check "cd: upload credentials are confined to publishing" assert_read_only_index "$CD_JSON"
UPLOAD_IN_BUILD=$(mutate upload-in-build '.jobs["build-images"].steps[0].env.TOKEN = "secrets.UV_PUBLISH_PASSWORD"')
check_detects "regression: image builds can read package upload credentials" assert_read_only_index "$UPLOAD_IN_BUILD"

echo "all workflow gate tests passed"
