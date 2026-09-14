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
to_json "$CI" "$CI_JSON"
to_json "$CD" "$CD_JSON"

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
[ jobnames[] | select(startswith("promote-prod-") or startswith("verify-prod")) ] as $prod
| if ($prod | length) == 0 then
    "no prod jobs found - this check would be vacuous"
  else
    $prod[] as $n
    | select(skipproof($n; "verify-stgn") | not)
    | $n + ": not gated on needs.verify-stgn.result == success, so a skipped verify-stgn promotes"
  end
JQ

cat > "$TMP_DIR/promote-version.jq" << 'JQ'
def runs($n): [ ($J[$n].steps // [])[] | (.run // "") | tostring | gsub("[ \t\r\n]+"; " ") ];
[ jobnames[] as $n | runs($n)[] | select(contains("deploy.sh stable")) ] as $promotes
| if ($promotes | length) == 0 then
    "no stable promotion found - this check would be vacuous"
  else
    $promotes[]
    | select(contains("--version") | not)
    | "a stable promotion that names no version, so it promotes whatever stgn points at: " + .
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
  | select((startswith("promote-prod-") | not)
           and (startswith("verify-") | not)
           and (endswith("-ok") | not)) ] as $stgn
| if ($stgn | length) == 0 then
    "no stgn-side jobs found - this check would be vacuous"
  else
    $stgn[] as $n
    | select(failproof("verify-stgn"; $n) | not)
    | "verify-stgn still runs when " + $n + " fails"
  end
JQ

cat > "$TMP_DIR/verify-lists.jq" << 'JQ'
[ jobnames[] | select(startswith("publish-") or startswith("deploy-stgn-")) ] as $pop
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
assert_promote_names_version() { q "$1" "$TMP_DIR/promote-version.jq"; }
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

ALL_GREEN='{"affected":"success","versions":"success","build":"success","test":"success","test-huge":"success"}'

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

# A service the tier splitter knows but no tier holds deploys nowhere, and CD still reports green.
assert_deploy_tiers() {
  local tiers
  # Gradle already refuses a service without a tier; what it cannot see is cd.yaml's side.
  tiers=$(sed -n -E 's/^ *val TIERS = listOf\((.*)\)$/\1/p' "$ROOT/build.gradle.kts" \
    | tr -d ' "' | tr ',' '\n' | grep -v '^$' || true)
  if [ -z "$tiers" ]; then
    echo "could not read Deployable.TIERS from build.gradle.kts - this check would be vacuous"
    return 0
  fi
  printf '%s\n' "$tiers" | while IFS= read -r t; do
    for stage in deploy-stgn promote-prod; do
      jq -e --arg j "$stage-$t" --arg o "tier_$t" \
        '(.jobs[$j].strategy.matrix.service // "") | contains($o)' "$1" > /dev/null ||
        echo "$stage-$t does not read \$o from the affected job, so tier $t ships the wrong set"
    done
  done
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

# ---------------------------------------------------------------------------
# Cases
# ---------------------------------------------------------------------------

check "every prod job is gated on verify-stgn success" assert_prod_gate "$CD_JSON"
check "every shipping job is gated on the version check" assert_version_gate "$CD_JSON"
check "verify-stgn observes a failure of every stgn job" assert_verify_observes_stgn "$CD_JSON"
check "verify-stgn lists the publish and deploy jobs in needs" assert_verify_lists_stgn "$CD_JSON"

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

check "every deploy script exists and is executable" assert_deploy_scripts_runnable
check "every deploy tier has stgn and prod jobs that consume it" \
  assert_deploy_tiers "$CD_JSON"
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

check_verdict "a PR cannot skip anything but test-huge" pull_request \
  "$(jq -c '.versions = "skipped"' <<< "$ALL_GREEN")" 'versions (skipped)'

check_verdict "a failure does not pass" merge_group \
  "$(jq -c '.test = "failure"' <<< "$ALL_GREEN")" 'test (failure)'

check_verdict "a cancelled job does not pass" merge_group \
  "$(jq -c '.build = "cancelled"' <<< "$ALL_GREEN")" 'build (cancelled)'

check_verdict "a PR that failed test-huge does not pass" pull_request \
  "$(jq -c '.["test-huge"] = "failure"' <<< "$ALL_GREEN")" 'test-huge (failure)'

# tests_needed=false: no changed path reaches a test, so the tiers skip and the run still passes.
UNTESTED='{"affected":{"result":"success","outputs":{"tests_needed":"false"}},
           "versions":"success","build":"skipped","test":"skipped","test-huge":"skipped"}'

check_verdict "a docs-only run skipping every tier passes" merge_group "$UNTESTED" ''

check_verdict "the pardon covers the tiers only, not the version check" merge_group \
  "$(jq -c '.versions = "skipped"' <<< "$UNTESTED")" 'versions (skipped)'

check_verdict "the pardon covers a skip only, not a failure" merge_group \
  "$(jq -c '.build = "failure"' <<< "$UNTESTED")" 'build (failure)'

check_verdict "a tier that skips while tests were needed does not pass" merge_group \
  "$(jq -c '.affected.outputs.tests_needed = "true"' <<< "$UNTESTED")" \
  'build (skipped)
test (skipped)
test-huge (skipped)'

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
ROUND1=$(mutate round1 '.jobs["promote-prod-tool"]["if"] = strenv(ROUND1_IF)')
check_detects "regression: a prod job promoting on a skipped verify-stgn" assert_prod_gate "$ROUND1"

# Round 2: verify-stgn does not list the publish jobs, so a failed publish is unobserved.
export ROUND2_IF="!cancelled() && needs.versions.result == 'success' && !contains(needs.*.result, 'failure') && !contains(needs.*.result, 'cancelled') && needs.affected.outputs.any == 'true'"
ROUND2=$(mutate round2 '.jobs["verify-stgn"].needs |= map(select(. != "publish-libs" and . != "publish-tool-stgn")) | .jobs["verify-stgn"]["if"] = strenv(ROUND2_IF)')
check_detects "regression: verify-stgn missing the publish jobs from needs" \
  assert_verify_lists_stgn "$ROUND2"
check_detects "regression: verify-stgn blind to a failed publish job" \
  assert_verify_observes_stgn "$ROUND2"

NO_VERSIONS=$(mutate no-versions '.jobs["publish-libs"].needs |= map(select(. != "versions"))')
check_detects "regression: a shipping job publishing without the version gate" \
  assert_version_gate "$NO_VERSIONS"

export NO_VERSION_RUN="./tool/deploy.sh stable --no-deps"
NO_PROMOTE_VERSION=$(mutate no-promote-version \
  '(.jobs["promote-prod-tool"].steps[] | select(.name == "Promote") | .run) = strenv(NO_VERSION_RUN)')
check_detects "regression: a stable promotion dereferencing the stgn pointer" \
  assert_promote_names_version "$NO_PROMOTE_VERSION"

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

export BARE_TOOL="needs.affected.outputs.tool == 'true'"
SKIP_HOP=$(mutate skip-hop '.jobs["publish-tool-stgn"]["if"] = strenv(BARE_TOOL)')
check_detects "regression: a bare gate two hops below a skippable job" \
  assert_self_gated_skips_alone "$SKIP_HOP"

export STALE_TIER='${{ fromJSON(needs.affected.outputs.tier_core) }}'
UNTIERED=$(mutate untiered \
  '.jobs["promote-prod-gate"].strategy.matrix.service = strenv(STALE_TIER)')
check_detects "regression: a deploy tier no job matrix consumes" \
  assert_deploy_tiers "$UNTIERED"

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

export BARE_TIER="needs.affected.outputs.tests_needed == 'true'"
BARE_TEST=$(mutate bare-test '.jobs["test"]["if"] = strenv(BARE_TIER)' "$CI" "$CI_JSON")
check_detects "regression: a tier gated below a job that skips with the tiers" \
  assert_self_gated_skips_alone "$BARE_TEST"

RENAMED_CHECK=$(mutate renamed-check '.jobs["ci-ok"].name = "CI"' "$CI" "$CI_JSON")
check_detects "regression: ci-ok renamed out from under main's ruleset" \
  assert_required_check_name "$RENAMED_CHECK"

echo "all workflow gate tests passed"
