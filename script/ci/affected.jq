# What a change set ships. Input: the changed paths, one per line (see affected.sh).
# --slurpfile manifest: build/ci/deployables.json. --argjson ignored/testIrrelevant:
# the prefix lists.
# --arg deleted: the changed paths that are deletions, newline-separated.
def under($prefix): . == $prefix or startswith($prefix + "/");
def hits($file; $prefixes): any($prefixes[]; . as $prefix | $file | under($prefix));
def owner($file; $dirs): [ $dirs[] | . as $dir | select($file | under($dir)) ]
  | sort_by(length) | last;
# Root-level prose ships nowhere; prose inside a module does (the CLI's task templates).
def skipped($file): hits($file; $ignored)
  or (($file | contains("/") | not) and ($file | endswith(".md")));
# Paths a deployable claims by itself, the version file included: bumping it is a change to it.
def claimed($dep): ($dep.extraPaths // []) + ([$dep.versionFile] | map(select(. != null)));
def shipped($file; $dirs; $modules): owner($file; $dirs) as $dir
  | $dir != null and ($modules | index($dir)) != null;

split("\n") | map(select(length > 0)) as $changed
| ($deleted | split("\n") | map(select(length > 0))) as $gone
| $manifest[0] as $m
| ($m.projects // {}) as $projects
| ($m.deployables // {}) as $deployables
| ($projects | keys) as $dirs
| ([ $deployables[] | (.modules // [])[] ] | unique) as $modules
| ([ $changed[] | select(skipped(.) | not) ]) as $files
| ([ $files[] | owner(.; $dirs) | select(. != null) ] | unique) as $owned
| [ $deployables
    | to_entries[]
    | . as $e
    | select(
        any(($e.value.modules // [])[]; . as $mod | ($owned | index($mod)) != null)
        or any($files[]; . as $f | hits($f; claimed($e.value)))
      )
    | .key
  ] as $affected
# A Maven version-file change explicitly requests publication.
| ([ $affected[] | . as $name | $deployables[$name] as $dep
     | select($dep.kind != "maven-lib" or ($files | index($dep.versionFile)) != null)
   ]) as $releases
| def kinds($of; $ks): [ $of[] | . as $n | select($deployables[$n].kind | IN($ks[])) ] | sort;
  def rows($of): [ $deployables
                   | to_entries[]
                   | . as $e
                   | select((($of | index($e.key)) != null) and $e.value.versionFile != null)
                   | { name: $e.key, file: $e.value.versionFile, format: $e.value.versionFormat,
                         paths: [$files[] | . as $f
                           | select((($e.value.modules // []) | index(owner($f; $dirs))) != null
                                    or hits($f; claimed($e.value)))] }
                     + (if $e.value.artifactUrl != null then {artifactUrl: $e.value.artifactUrl} else {} end) ];
  # Which deployables a path marks, the ignore list aside: a Gradle module, or a claimed path.
  def marks($file): [ $deployables | to_entries[] | . as $e
                      | select((($e.value.modules // []) | index(owner($file; $dirs))) != null
                               or hits($file; claimed($e.value)))
                      | $e.key ];
  # Deploy config by layout: a `helm`, `stgn` or `prod` directory is read by cd.yaml alone, so such
  # a path still marks its deployable for deploy but owes the tiers nothing.
  def deployOnly($file): any(($file | split("/"))[:-1][]; . == "helm" or . == "stgn" or . == "prod");
  # Provably irrelevant to every job: prose and CI machinery by prefix, deploy config by layout, or
  # a path every deployable of which is one no test exercises.
  def owesNothing($file): hits($file; $testIrrelevant)
    or deployOnly($file)
    or (marks($file) as $m
        | ($m | length) > 0 and all($m[]; $deployables[.].tested == false));
  # Build machinery decides what compiles, so `build` catches a break in it and no tier adds to
  # that. A module build file is here; the root one owes nothing (testIrrelevant).
  def owesBuildOnly($file): hits($file; $buildOnly) or ($file | endswith("/build.gradle.kts"));
  # Only the docker tier reads these: it runs the compose stack.
  def owesHugeOnly($file): hits($file; $hugeOnly);
  # Marking nothing proves nothing - examples/, test.sh, an unplaceable path - so such a path owes
  # every job.
  def owesAll($file): (owesNothing($file) or owesBuildOnly($file) or owesHugeOnly($file)) | not;
{
  affected: ($affected | sort),
  # One matrix for both deploy stages: every affected deployable that ships through a script.
  deploy: ([ $deployables | to_entries[] | . as $e
             | select((($affected | index($e.key)) != null) and $e.value.stgn != null)
             | $e.key ] | sort),
  libs: kinds($releases; ["maven-lib", "py-lib"]),
  tool: (kinds($affected; ["cli"]) | length > 0),
  bridge: (kinds($affected; ["native-dep"]) | length > 0),
  wheels: ((kinds($affected; ["py-lib"]) | length > 0) or ($affected | index("pytorch-agent-bridge") != null)),
  native_wheels: ($affected | any(. == "ifed-agent-abi" or . == "pytorch-agent-bridge")),
  # An empty change set means the diff base is wrong, not that nothing needs testing. Separate flags,
  # one per job, so no gate is excused by a flag that does not govern it.
  build_needed: (($changed | length) == 0 or any($changed[]; owesNothing(.) | not)),
  tests_needed: (($changed | length) == 0 or any($changed[]; owesAll(.))),
  huge_needed: (($changed | length) == 0 or any($changed[]; owesAll(.) or owesHugeOnly(.))),
  sdk_needed: (($changed | length) == 0 or any($changed[]; hits(.; $sdkRelevant))),
  session_key_test_needed: (($changed | length) == 0 or any($changed[];
    under("auth/apikey") or . == "script/common/upgrade.sh" or . == "script/ci/test_session_key_deploy.py")),
  bumps: rows($releases),
  # Ignoring a shipped or explicitly claimed path hides a deployment change.
  shadowed: [ $changed[] | . as $f | select(hits($f; $ignored) and (marks($f) | length > 0)) ],
  unowned: [ $files[]
             | . as $f
             | select(
                 (shipped($f; $dirs; $modules) | not)
                 and (any($deployables[]; . as $dep | hits($f; claimed($dep))) | not)
                 # The manifest is dumped at HEAD, where a deleted path owns nothing.
                 and (($gone | index($f)) == null)
               ) ],
  changed: $changed
}
| . + { any: ((.affected | length) > 0), native_needed: (.build_needed or .sdk_needed) }
