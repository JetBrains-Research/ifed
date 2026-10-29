# CI/CD

[IFED](../../README.md) / [Docs](../README.md) / [Deploy](README.md) / CI/CD

[`ci.yaml`](../../.github/workflows/ci.yaml) gates pull requests.
[`cd.yaml`](../../.github/workflows/cd.yaml) is a manually dispatched legacy deployment path.
Public CD rejects API gateway changes; hosted gateway deployment uses the private overlay. Both
workflows decide what to touch from the same affected-set resolver. A separate
[`native-cache.yaml`](../../.github/workflows/native-cache.yaml) seeds native build caches on `main`.

## What runs when

| Trigger | Workflow | Outcome |
|---------|----------|---------|
| Pull request | `ci.yaml` | build + the four fast JVM tiers + Python SDK tests + version gate |
| Merge queue | `ci.yaml` | the same, plus the huge tier |
| Manual dispatch | `cd.yaml` | build candidates, deploy stgn, verify, publish libs, promote prod, verify; rejects API gateway changes |
| Push to `main` | `native-cache.yaml` | restore or build the shared host native bridge cache |
| Push to `main` | `docker-cache.yaml` | seed per-service Docker layer caches for the huge tier |

### CI jobs

| Job | Runner | Does |
|-----|--------|------|
| `affected` | `ubuntu-24.04` | resolves the affected set, runs the resolver, example-gate and workflow-gate self-tests |
| `versions` | `ubuntu-24.04` | `script/ci/check-versions.sh` — blocking version gate |
| `native` | `ubuntu-latest-8-cores-x64` | prepares one verified host agent bridge artifact when `native_needed` is true |
| `build` | `ubuntu-latest-8-cores-x64` | `./gradlew build -x test`; skipped when `build_needed` is false |
| `test (tiny/small/medium/big)` | `ubuntu-latest-8-cores-x64` | `./test.sh --<tier>`, one job per tier |
| `test-sdk` | `ubuntu-latest-8-cores-x64` | Python SDK suite; runs on relevant PR and merge-queue changes without Docker or the full JVM build |
| `test (huge)` | `ubuntu-latest-8-cores-x64` | `./test.sh --huge` — Docker and examples; merge queue only |
| `ci-ok` | `ubuntu-24.04` | the single required status check; its context is its display name, `CI OK` |

`ci-ok` is the single required check, and the workflow file it runs comes from the PR head — so a
PR can write `if: false` on any job. Its verdict (`script/ci/ci-verdict.jq`) therefore demands
`success` from every job, with one exception: `test-huge` may be `skipped` on any event but
`merge_group`, which is where its `if:` sends it. That one gate also keeps the tier off fork PRs,
which cannot authenticate to the index the Docker image builds pull from. `ci-ok` names both
cases in its summary. `script/ci/workflow-gates.test.sh` pins the gate and the `merge_group`
trigger together: losing either would make the pardon permanent and the tier would never run.

The second pardon is the gate flags: `native`, `build`, the JVM tiers, the SDK suite and the docker tier may each be
`skipped` when the `affected` job reported that no changed path reaches *that* job (see
[affected detection](#affected-detection)). Each job is pardoned by its own flag —
`native_needed`, `build_needed`, `tests_needed`, `huge_needed`, `sdk_needed` — so a flag never excuses a gate it does not govern.
The verdict reads them off `needs.affected.outputs`, so a `skipped` job is pardoned only on a run
whose resolver said so — a PR that writes `if: false` on a tier still fails.

**The merge queue is load-bearing.** A `pull_request` run grades a PR against its own branch
point, so two PRs opened from the same commit can each bump `ifed` 1.0.0 → 1.0.1 and both
pass. Only the `merge_group` run re-grades the second against a `main` that already carries
1.0.1. Without a merge queue on `main`, the second merge lands, CD sees a bump against the last
deployed sha, and `publish-dist` silently drops the duplicate wheel while the Maven publish
overwrites — exactly what the gate exists to stop. Enable the merge queue and require `ci-ok`.
It is also the only place the `huge` tier runs.

The queue's `check_response_timeout_minutes` is **180**, deliberately above `test-huge`'s own
`timeout-minutes: 150`: whichever of the two is smaller owns the deadline, and only the job's cap
produces a readable failure. An entry whose checks have not reported in time is dropped from the
queue rather than failed — nothing re-enqueues it (auto-merge is disabled on this repo), and the
run's ninety minutes are lost. Five cycles measured before the example phase was cut to the smoke
set took 90, 95, 102, 106 and 106 minutes, all of it `test-huge`; every other job is done twenty
minutes in. The smoke set brought a cycle to 62 minutes, 54 of them `test-huge`. Raising the
timeout only buys patience; splitting the tier itself is #291.

### Shared native bridge

The `native` job prepares the host PyTorch agent bridge once whenever `build_needed` or
`sdk_needed` is true (`native_needed`). It restores an exact cache match or compiles on a miss,
then uploads one `native-bridge` artifact for Build, small/medium/big tests, SDK tests, and the
host portion of the huge tier. SDK tests remain independent of the full JVM build. The tiny
tier does not download the artifact.

[`native-bridge.py`](../../script/ci/native-bridge.py) fingerprints native sources, CMake and
Gradle build inputs, libtorch version, OS, architecture, CPU/CUDA variant, compiler flags, and
installed C++/CMake/Rust/Java toolchain versions. Python SDK sources, the Python Makefile, and
workflow YAML are excluded. Native changes and toolchain upgrades invalidate the cache;
Python-only changes reuse it. There are no fallback cache keys.

The shared [`prepare-native`](../../.github/actions/prepare-native/action.yaml) action builds,
seals a manifest with library checksums, verifies it, and saves the cache before tests run.
[`native-cache.yaml`](../../.github/workflows/native-cache.yaml) runs the same action on every
push to `main`, creating cache entries readable by new PRs and merge-queue runs. PR caches are
otherwise confined to their own refs. A first run, a toolchain change, or a race with the main
seeder can still require compilation.

Consumers set `IFED_PREBUILT_NATIVE_DIR` to the downloaded directory and `IFED_NATIVE_FINGERPRINT`
to the producer job output. Gradle verifies the source/platform identity and payload checksums,
then copies the libraries into its usual `native-libs` output. A missing, corrupt, or mismatched
artifact fails instead of silently rebuilding. `-Pifed.prebuiltNativeDir=<directory>` is the
corresponding Gradle option; the fingerprint environment variable is still required. Without
this option or environment variable, normal local native builds are unchanged.

For a locally built bridge, create a reusable snapshot with:

```bash
./gradlew :engine:pytorch:agent:copyLibtorchDeps --no-configuration-cache
python3 script/ci/native-bridge.py seal engine/pytorch/agent/build/native-libs
cp -R engine/pytorch/agent/build/native-libs /tmp/ifed-prepared-native
export IFED_PREBUILT_NATIVE_DIR=/tmp/ifed-prepared-native
export IFED_NATIVE_FINGERPRINT=$(python3 script/ci/native-bridge.py fingerprint)
./gradlew :engine:pytorch:agent:copyLibtorchDeps --no-configuration-cache
```

This cache covers the host agent bridge and its libtorch dependencies. The server bridge and
seccomp shims retain their own build paths and caches.

Hive staging images reuse the published CPU bridge tarball from the dependency repository.
The matching `ifed-agent-abi` wheel supplies the `_play` library omitted from that tarball. The staging script
checks the tarball checksum and passes a temporary `hivebridge` build context to Docker.
Compose uses its existing `bridge-seed` context. Both image paths set `IFED_PREBUILT_NATIVE_DIR`
and `IFED_PREBUILT_NATIVE_VERSION_FILE`; Gradle checks the source-derived bridge version,
architecture, and required libraries before copying them, without registering CMake or download
tasks. The fingerprint check above still applies to host CI artifacts.

`IFED_CMAKE_JOBS` is forwarded as a Docker build argument for Hive and the Linux bridge
builders. It defaults to `1` for emulated builds; native CD runners use the workflow's `4`.

### Docker image caches

The huge tier builds and loads its Compose images through
[`build-ci-images`](../../.github/actions/build-ci-images/action.yaml) before running tests.
Buildx Bake reads the existing Compose build definitions, including the `bridge-seed` dependency
and index secrets. Each service has its own GitHub Actions cache scope for `linux/amd64`;
`mode=max` retains intermediate build layers. A single BuildKit worker slot bounds concurrent
build steps. Failed builds retry once and then fail the job; cache-export failures do not hide
build failures or prevent tests from running.

Image-only services (including Prometheus, Grafana, and Temporal UI) are pulled before the build,
so they are also available when examples start with pulling disabled.

[`docker-cache.yaml`](../../.github/workflows/docker-cache.yaml) seeds the same caches on every
push to `main`, making them readable from subsequent merge-queue refs. A cold cache or an input
change still builds the affected layers. BuildKit cache mounts (such as Gradle's dependency
cache) are not exported by the layer cache, and broad `COPY . .` layers still invalidate when
repository inputs change. Cache hits and build durations appear in the separate image-build
step; cache warming does not deploy images or start services.

CI sets `IFED_COMPOSE_PREBUILT=true` only after the image build succeeds. The examples then use
`docker compose up --no-build --pull never`; missing images fail instead of building or pulling.
Local example runs keep their usual `up --build` behavior.

### Gradle cache

Actions caches are branch-scoped and a pull-request cache is unreadable from `main`, so nothing CI
writes ever reaches CD. CI's own writer is `build`; every other Gradle job in either workflow sets
`cache-read-only: true`, which keeps one authoritative entry per run instead of a race between
eight.

`versions` is CD's only writer, and it is a **partial** one: it runs a single Gradle task
(`checkBridgeAbiLock`), so the entry it saves never resolved the configurations the heavy readers
need (`:tool:shadowJar`, the deploy and promote jobs). CD is warmer than cold, not warm. `versions`
is also gated on `.any`, so a docs-only push refreshes nothing. Adding `cache-read-only: true`
there for consistency would silently make CD cold again.

None of that reaches the service images, which build their JARs inside `FROM gradle:<version>` and
keep their own BuildKit cache mount at `/root/.gradle` — the image runs as root with no
`GRADLE_USER_HOME`, so that is the path Gradle actually reads. They invoke the image's `gradle`
rather than `./gradlew`, which would fetch its own distribution on every build, past any cache
mount; `build.gradle.kts` fails the build if the `FROM` tag and the wrapper version drift apart.

### Runners

Every job runs on a runner the `jetbrains` org provides, not on a public GitHub label.
`ubuntu-latest-8-cores-x64` comes from the enterprise; `federated-compute-macos-arm64` is an
org-hosted macOS arm64 runner in the `federated-compute` group, and its name *is* its label.
A label no runner carries does not fail the job — it leaves it queued until the timeout
expires, so never guess one.
`script/ci/workflow-gates.test.sh` pins the allowed set, so a typo fails the gate instead of CD.

`:engine:sandbox:isolation:linux` compiles its seccomp shims for both x86_64 and aarch64 inside
`alpine:3` containers, so every Linux job that builds the project (`build`, `test`, `test-huge`,
`build-agent-sdk`, `deploy-stgn`) sets up QEMU first. Without it the arm64 container exits with
`exec format error`. `:engine:pytorch:agent` and `tool/deploy.sh stable` do not reach those tasks
and need no emulation.

Both workflows export `IFED_CMAKE_JOBS=4`. `:engine:pytorch:agent:cmakeBuild` otherwise runs
`cmake --build -j` with no limit, and 18 parallel libtorch translation units exhaust the
runner's memory — the job dies with `The runner has received a shutdown signal`, not with a
Gradle error. The emulated bridge Dockerfiles pin the same variable to `1`. `Dockerfile.bridge`
calls `cmake` directly rather than through Gradle, so it carries its own `ARG IFED_CMAKE_JOBS=4`;
without it the docker-mode example suite killed the runner the same way.

Every Linux test job clears `kernel.apparmor_restrict_unprivileged_userns` before running the
suite. Ubuntu 24.04 sets it to `1`, which denies the `uid_map` write inside a new user namespace.
The sandbox takes that path whenever it has no `CAP_SYS_ADMIN` — as on a runner — so without the
sysctl every process-isolation test fails with
`unshare: write failed /proc/self/uid_map: Operation not permitted`.

`:setupPytorchVenv` pins `UV_PYTHON=3.13`. Simulation syncs the executor project, which requires
exactly 3.13, into that same venv; when uv built it with another minor it deletes and rebuilds the
venv under the running tests, which wipes the repo-built `ifed` packages and races the second test
fork. It stays hidden on a machine whose default interpreter is newer than 3.13, where uv picks
3.13 on its own.

Both workflows also export `UV_PYTHON=3.13` for the same reason one level up: `ifed task run`
creates a task venv from the example's own `pyproject.toml`, every example allows `>=3.10,<3.14`,
and the simulation refuses to run a task venv whose minor differs from its own with
`the task venv reports python=3.12, simulation runs 3.13`.

The `huge` tier runs the example suite with `--smoke`, so each of its three modes (`test`,
`simulation`, `docker`) runs `kotlin-counter` and `pytorch-text-session` and nothing else: one
example per engine, both carrying their data inline, which is what a deployment check needs. The
`stgn` and `prod` modes restrict themselves the same way with or without the flag, so `verify-stgn`
and `verify-prod` run two examples instead of 18. A `--filter` names the examples itself and wins
over the smoke set, and a plain local `./examples/test.sh` still runs the full matrix.

The huge CI job builds Compose images one at a time (`COMPOSE_PARALLEL_LIMIT=1`, with Bake
disabled) to limit concurrent Gradle JVMs. During image builds, the harness logs available host
memory and disk space once a minute so diagnostics survive a runner shutdown.

`:engine:sandbox:agent:service:processResources` compiles a diagnostic plan with the test venv, so
`:setupPytorchVenv` — a `uv sync` of `engine/pytorch/python/uv.lock` — is reachable from both
`./gradlew build` and `:tool:shadowJar`. Every job that runs either installs uv. The four jobs that
run Gradle without it (`affected`, `bridge-macos`, `bridge-linux`) only resolve the project graph
or build the agent bridge, and neither reaches the venv.

### CD stages

```
affected -> versions -> bridge / wheel / SDK candidate builds
                          -> test-wheels -> stage-candidates
                            -> build-images -> deploy-stgn -> verify-stgn
                              -> publish-libs -> promote-prod -> verify-prod
```

Bridge builds upload run artifacts without cloud or publication credentials. An already published
source hash reuses the existing archive and checksum; a new source hash builds a new candidate. `stage-candidates`
copies the native archives into the staging dependency bucket. `build-images` consumes the same
archives and wheels; the executor receives its server ABI wheel through a named build context.
Staging example task environments use direct wheel overrides, so they cannot resolve a different
SDK wheel from the index. Unchanged native wheels are reused from the release index.

`publish-libs` requires successful staging verification and uploads the exact candidate wheels,
SDK JARs, and native bridge archives. Production promotion also requires successful publication.
The staging CLI channel remains available before verification because the example suite uses it;
the stable CLI channel and production services remain gated on staging verification.

Image, bridge, and native-wheel builds use GitHub Actions layer caches with `mode=max`, separate
scopes per target/platform, and the main branch's cache isolation. Local builds omit remote caching
unless `IFED_DOCKER_CACHE=1` is explicitly set. Transient retries retain completed layers.

One image tag per run: `main-<short-sha>`, computed in `affected` and passed explicitly to every
`upgrade.sh`, so prod promotes exactly the tag staging graded. `wheels-pure` builds the SDK and
server ABI wheels once on Linux. Native wheel builds run only when `ifed-agent-abi` or
`pytorch-agent-bridge` is affected; SDK-only releases skip both native build jobs.

The `test-wheels` matrix downloads the built wheels and runs a clean install and a local training
task on macOS arm64 and Linux x86_64. For pure Python changes, it resolves the SDK's pinned agent
ABI from the package index with `IFED_TEST_PUBLISHED_AGENT=1`; only binary wheels are accepted.
For native changes, it requires the freshly built host-platform wheel. Missing native artifacts
never silently fall back to published packages. Linux arm64 wheels are built but not executed.
Wheel publication requires successful tests on both hosts, including when native builds skip.

`build-agent-sdk` builds the Maven SDK's fat JAR and sources JAR, including its diagnostic plans
and the fat-JAR package checks. `publish-libs` downloads those exact artifacts and invokes
`script/ci/publish-agent-sdk.sh`, which fails if either JAR is missing and excludes both JAR
producer tasks from Gradle publication. Only publication metadata is generated there; the SDK,
diagnostic plans and native bridge are not rebuilt. Native compilation needed by the SDK's
diagnostic plan can still run in `build-agent-sdk`.

Wheel uploads use Twine through `uv tool run`, so publishing does not synchronize or build the
Python workspace.

Each stage is **one matrix job** over `affected.outputs.deploy` — the affected deployables that
declare an `upgrade.sh` pair, the CLI among them. Nothing in a `helm upgrade` orders one against
another: the tier order in [helm](helm.md) is a fresh-cluster bring-up concern, and CD only
upgrades releases that already exist, with `--atomic --wait`. So the square deploys the changed
set in parallel and the run shows one node per stage instead of a chain of five. An empty deploy
set skips the job, which is not a failure.

The CLI is a matrix entry like any service: `tool/stgn/upgrade.sh` and `tool/prod/upgrade.sh` wrap
`tool/deploy.sh`, so `cd.yaml` needs no CLI-shaped branch. `build-images` holds the image build toolchain and a registry identity.
`deploy-stgn` requires prebuilt images and holds the staging cluster identity; its tool entry
still needs JDK, Gradle, and uv to build the staging CLI.

Cluster credential fetches during deployment and production promotion retry transient transport
errors, throttling, and temporary HTTP failures up to five times, waiting 5, 10, 20, and 40 seconds
between attempts. Permission and configuration errors fail immediately.

A matrix job cannot export a per-entry job output, so the tool version crosses the gate as an
artifact: the `tool` entry of `deploy-stgn` uploads `tool/build/dist/version.txt` as
`tool-version`, and the `tool` entry of `promote-prod` unpacks it back into `tool/build/dist`,
where `tool/prod/upgrade.sh` reads it. That keeps the rule that prod promotes the exact version
stgn verified, never whatever the stgn channel points at by then.

The build jobs gate themselves: `bridge-*` on `.bridge`, `wheels-pure` on `.wheels`, and
`wheels-macos` / `wheels-linux` on `.native_wheels`. `.wheels` covers Python package releases and
native bridge changes; `.native_wheels` covers the agent ABI package and native bridge inputs.
CD bridge builds produce candidates without publishing. `publish-dist`
uploads with `--skip-existing`, so an unbumped version publishes nothing either way. `publish-libs`
therefore carries `!cancelled()` — without it, one self-gated build job skipping would skip the
whole publish and deploy chain, and `cd-ok` would read that as green.

The diff base is the head of the **last successful CD run**, not the previous push. CD serializes
on `concurrency: cd-main`, and GitHub drops a queued run when a newer one arrives: with a per-push
base the dropped run's commits would appear in no run's diff and their services would never deploy.
Reading the last green run makes the diff cumulative, so a displaced push is picked up by the next
one, and a failed run's commits stay in scope until a run actually ships them. It falls back to
`github.event.before`, then to `HEAD~1`, on the first run or after a force-push.

A skipped job is not a passed job. Since a stage is legitimately skipped when the change set
reaches no deployable, the gates cannot read `needs.*.result != 'failure'` and stop there: every job that
publishes or deploys demands `needs.versions.result == 'success'`, and every prod job demands
`needs.verify-stgn.result == 'success'`, so a blocked gate cannot be mistaken for a clean run.
`cd-ok` runs with `if: always()` and prints every job's result — the failure that skipped the rest
of the graph is always in that list.

The same rule applies inside the two verify jobs: they tee the suite to a log and hand it to
`script/ci/check-examples.sh` (see [Verify gate](#verify-gate)), because a suite that verified
nothing must not promote to prod, nor report prod as verified.

The tool's prod promotion rsyncs the deps buckets as well as moving the channel pointer, and it
only runs when the tool is in the deploy set. That is safe because every bridge path lives under
`engine/pytorch/agent/`, which is in `:tool`'s Gradle closure: `bridge` affected implies `tool`
affected, so there is no run that publishes new deps and skips their promotion. Moving a bridge
path out from under that module would break the implication.

There is no automatic prod rollback: `helm_deploy` is already `--atomic --wait`, and rolling back one
service out of a promoted set can leave a worse mix than the forward state. Use
`helm rollback` as described in [helm](helm.md).

## Affected detection

`script/ci/affected.sh <base-sha>` answers "what does this change ship?".

Deployables are declared once in the root `build.gradle.kts`; `./gradlew dumpDeployables` writes
`build/ci/deployables.json` with every deployable, the transitive closure of its Gradle project
dependencies, its `extraPaths` and its `tested` flag. The closure is taken over **every configuration a module
declares** except test-scoped ones, so custom configurations count too — `workerJar` reaches the
sandbox worker's engines, `bridgeVersion` and `agentAbiVersion` reach the C++ bridge — while
`testImplementation` never widens the deploy set. The resolver then:

1. owns each changed file by **longest-prefix match** over the project dirs and marks every
   deployable whose module closure contains that dir;
2. also marks a deployable when a changed path starts with one of its `extraPaths` prefixes or is its
   `versionFile` (Dockerfile, `helm/`, `stgn/`, `prod/`, `VERSION` — the JVM graph cannot see those);
3. ignores `docs/`, `.claude/`, `infra/`, `.devcontainer/`, `.run/`, `examples/`, `qodana.yaml`,
   `.editorconfig`, `.gitignore`, `test.sh`, `docker-compose.yaml`, `.env`, `.tmp/`, the build
   system and the CI machinery (`gradlew`, `gradlew.bat`, `gradle/`, `gradle.properties`,
   `settings.gradle.kts`, root `build.gradle.kts`, `buildSrc/`, `script/common/`, `script/ci/`,
   `.dockerignore`, `.github/`, `.gitmodules`), the uv workspace root
   (`engine/pytorch/python/{pyproject.toml,uv.lock,playground,README.md}`), Python build/test
   orchestration (`engine/pytorch/python/{Makefile,deploy.sh,test-wheels.sh,wheel-smoke.py}`),
   `engine/pytorch/python/diag-task/pyproject.toml` (a stamped pin the diagnostic-plan compile does
   not read), the two test-only modules (`artifactStorage/gcp/server`,
   `engine/factory/inproc/server`), `temporal/certs/` (local TLS material, excluded from every image
   context by `.dockerignore`), and **root-level** `*.md`.

There is no fan-out: a `gradle.properties` bump or a `cd.yaml` edit deploys **nothing**. Those
paths shape how a deployable is built, not what it is, and each one picks the change up on the
next deploy it has a reason to run. The alternative — marking all 17 — turned every build-system
touch into a full-fleet deploy and a 40-minute run.

Python orchestration changes still trigger SDK tests, but do not require new package versions.
Each ABI package is released when its own sources, metadata or packaging inputs change;
the agent ABI also has a bridge-version lock to detect native changes.

The ignore list is applied before ownership, so an ignored path really does mark nothing — which
means an entry that covers a shipping module would overrule the dependency graph in silence. The
resolver therefore fails when an ignored path is owned by a module some deployable ships: the two
test-only modules above are ignored only while nothing depends on them outside tests. It is
deliberately not a global `*.md` rule: `tool/src/main/resources/templates/{kotlin,pytorch}/README.md`
ships inside the CLI jar, and a change there must deploy the tool.

A changed path that is neither ignored nor owned **by a deployable** fails the resolver, printing the
paths. Owning is not the same as having an owner: Gradle auto-creates a container project for every
intermediate `include()` segment (`engine`, `driver/api`, `temporal`, …), and no deployable depends
on one, so a file directly under a container dir ships nowhere and is reported unowned. An
unplaceable path means the manifest has a gap, and deploying nothing for it is the worse answer.
Claim it in a deployable's `extraPaths` or add it to the ignore list in `script/ci/affected.sh`.
A new deployable is a new row in the manifest and nothing else: declaring `stgn`/`prod` puts it in
both deploy matrices on its own.

### Does this change need the tests?

Four flags sit beside the deploy set, one per gated job, and they are the only affected-set
outputs CI reads:

| flag | gates | false when no changed path is |
|------|-------|-------------------------------|
| `build_needed` | `build` | anything a job could check |
| `tests_needed` | `test (tiny/small/medium/big)` | test logic |
| `huge_needed` | `test (huge)` | test logic or compose config |
| `sdk_needed` | `test-sdk` | SDK/ABI Python sources, native bridge sources/build configuration, example fixtures, or SDK CI machinery |

So a docs-only PR costs a minute instead of ninety, and `ci-verdict.jq` pardons each skip on
exactly the runs that reported that job's flag. The first three are nested — `tests_needed` implies
`huge_needed` implies `build_needed` — so a JVM tier can never run without the build it needs. The SDK flag is independent: that job prepares its own native libraries.

Each changed path is sorted into one of four obligations, and the strongest claim in the change
set wins.

**Owes nothing**, one of three ways:

1. the path matches the test-irrelevant prefix list — `docs/`, `.claude/`, `.run/`,
   `.devcontainer/`, `.editorconfig`, `.gitignore`, `qodana.yaml`, `script/ci/`, `.github/` and
   **root** `build.gradle.kts`;
2. the path sits under a `helm`, `stgn` or `prod` **directory** — deploy config by layout, read by
   `cd.yaml` and by nothing else;
3. every deployable the path marks is one the manifest declares `tested = false`.

**Owes `build` only** — build machinery: `buildSrc/`, `gradle.properties`, `settings.gradle.kts`,
and any **module** `build.gradle.kts`. These decide what compiles, and `./gradlew build -x test`
is what proves that; no tier adds to it. The Gradle wrapper is deliberately *not* here:
`gradle/wrapper` pins the Gradle version, which changes how the tiers run, not just what compiles.
A module build file still **deploys** — it changes the artifact — so `driver/core/build.gradle.kts`
resolves to `deploy = ["driver", "tool"]` with `tests_needed = false`.

**Owes the docker tier only** — `docker-compose.yaml`, `.env`, `.dockerignore`. The huge tier runs
the compose stack, and no other job reads them.

**Owes everything** — everything else, which is the fallback and the safety property:
**a path that marks nothing has proved nothing**. `examples/`, `test.sh`, the Gradle wrapper and
any unplaceable path all keep every job. Only a positive answer from a list or the manifest buys a
skip. An empty change set owes everything too: that means the diff base is wrong, not that there
is nothing to test.

Rule 2 is the one that decouples the gates from the deploy set: `driver/helm/values.yaml` resolves
to every flag false **and** `deploy = ["driver"]`. Deploy config changes ship without paying for a
test run that would compile the same unchanged sources. It is a layout rule, not a manifest list,
because those directories sit under Gradle project dirs (`tool/prod`, `agent/hive/helm`) as often
as beside them, so the dependency graph claims some of them and `extraPaths` the rest — the segment
name is the one thing all of them share. A file merely *named* `prod` is not caught, and
`driver/server/Dockerfile` beside the chart still demands every job.

`script/ci/`, `.github/` and root `build.gradle.kts` are exempt for a different reason than prose:
the JVM tiers do not add to what the always-on `affected` job proves. Relevant SDK CI/build
changes still trigger `test-sdk`. The `affected` job runs `affected.test.sh`,
`check-examples.test.sh` and `workflow-gates.test.sh`, and that
last suite asserts the gate algebra itself — including that no tier can silently lose its gate or
its trigger, which is the one failure mode a workflow edit could otherwise hide. It also runs
`dumpDeployables`, which configures the root build script, so a root `build.gradle.kts` that does
not compile fails there whatever the gate says.

Two costs of the build-only class are real and worth naming. The root build file registers
`setupPytorchVenv`, `buildPytorchAgentAbiWheel`, `buildPytorchWheels` and `setupMeterVenv`, whose
*execution* only the huge tier exercises, so breaking one of those recipes ships and surfaces on
the next change that runs them. And `settings.gradle.kts` decides which modules exist at all, so
dropping a module from it removes its tests rather than failing them — `build` stays green and no
tier reports the loss.

`tested = false` today covers `api-gate`, `oauth-bearer`, `oauth-forward` and `monitoring` —
the four that contain no Kotlin at all, so no tier compiles them. Public CD rejects gateway
changes after affected resolution. `oauth-apikey` stays tested: it
has sources and its own `SessionTokenServiceTest`. The cost of the flag is real and worth naming:
the docker tier submits through the gateway at `localhost:15080` with the auth chain behind it, so
a change to gateway or auth *config* alone now ships without that tier ever exercising it.

Nothing else in CI reads the affected set. Each job is gated on its own boolean and never on the
deployable list beside it, which is what keeps a widened gate from turning into a skip that
reports green.

`script/ci/affected.test.sh` covers the resolver against a fixture manifest. Run it after editing
either the script or the manifest shape.

## Version gate

`script/ci/check-versions.sh <base-sha>` fails the PR when:

- a release candidate's `versionFile` (`agent/VERSION`, `engine/pytorch/python/VERSION`, both
  `abi/*/pyproject.toml`) is not **strictly greater** than at the base commit;
- `:engine:pytorch:agent:checkBridgeAbiLock` is stale (bridge sources changed under an unchanged
  `ifed-agent-abi` version). `updateBridgeAbiLock` refuses to record a changed hash under the
  same ABI version; bump `project.version` in `abi/agent/pyproject.toml` first;
- a changed Maven library's version already exists in its public artifact repository, or the
  repository cannot be checked;
- `make -C engine/pytorch/python stamp-version` changes tracked files (unstamped `==` pins);
- a committed `uv.lock` no longer resolves.

Reusing a published version can overwrite wheel hashes or fail Maven publication. Maven releases
are requested by changing the library's version file. SDK source, build, and test edits still
trigger their build/test gates, but do not request publication or require a version bump by
themselves. A requested release must increase the version and pass the Maven artifact URL check.
Fork PRs skip registry and lock-resolution checks with `IFED_SKIP_INDEX_CHECKS=1`.

Deployment and test outputs follow the deployables a **named path** reached through a module in
their Gradle closure, an `extraPath`, or their `versionFile`. Publication outputs use that set
with Maven libraries removed unless their version file changed. Python publication is unchanged.

| Field | Means | Used by |
|-------|-------|---------|
| `.affected` | every deployable the change reaches, Gradle dependents included | `.any`, the step summary |
| `.deploy` | those of them that declare an `upgrade.sh` pair: the services and the CLI | `deploy-stgn`, `promote-prod` |
| `.bumps` | affected versioned deployables and their triggering paths, with Maven releases explicitly requested | the bump gate |
| `.libs` | affected Python libraries and explicitly requested Maven releases | `publish-libs` |
| `.wheels` | true when that set holds a py-lib | `wheels-macos`, `wheels-linux` |

`.libs` and `.bumps` use the same release set, so an SDK edit without a version-file change cannot
republish the existing Maven version while bypassing the bump gate.

`IFED_SKIP_INDEX_CHECKS=1` drops the lock check for runs without index credentials (fork PRs).

## Verify gate

`examples/test.sh` fails on task or setup errors; an explicitly unsupported mode is `SKIP`.
The verification gate also rejects a run that verified nothing. `script/ci/check-examples.sh <log> <env>` reads the
suite's own summary line and fails when it is missing, appears more than once, reports zero
passes, or reports any skip at all. Neither smoke example declines remote execution,
so a skip in that set indicates incomplete verification. Both `verify-stgn` and `verify-prod` pipe the suite through `tee` and then run it.
Putting a remote-skipping example in the smoke set means raising `MAX_SKIPS` in that script.

The suite also has to fail inside the job's 90 minutes. Each submit gets `REMOTE_SUBMIT_TIMEOUT`
(600s), so the two-example smoke set costs at most twenty minutes against an unreachable server;
the full 18 could spend three hours and the job would be killed mid-list, with no summary for
`check-examples.sh` to read. After `REMOTE_MAX_STUCK_SUBMITS` (3) submits in a row that never
return, `examples/test.sh` stops, records the rest as `ERROR` and prints the summary, so the stage
fails with the reason visible however long the list grows.

The suite submits remote tasks, so the runner needs a CLI login. The CLI and Python SDK cache
Google device OAuth credentials under `~/.ifed/credentials/` by server URL, and `auth/bearer` accepts only
`@jetbrains.com` Google identities, so the CD service account's id token is rejected and a runner
has no browser to answer a device code with. `verify-stgn` and `verify-prod` therefore write
`IFED_CI_CREDENTIALS` to the selected server's hashed path before the suite and delete it after; the CLI refreshes the
token itself, as does the Python SDK. Without the secret, Python SDK submissions fail
immediately with authentication setup instructions; CLI submissions may block on a device
code until `examples/test.sh` times them out. The credentials JSON must include `client_id`
and `client_secret` alongside the tokens; replace older `IFED_CI_CREDENTIALS` secrets with
the complete file saved by a fresh `ifed login --server <URL>`.

## Rolling out the CD changes

Before merging changes to CD identities or secret names, complete the provisioning and migration
steps below. The workflow deliberately has no fallback to the old shared identity or repository
upload secrets. Both existing runner labels remain in use: `ubuntu-latest-8-cores-x64` and
`federated-compute-macos-arm64`.

The first run after a failed or displaced deployment includes all changes since the last
successful CD commit. Watch staging verification and publication before production promotion;
promotion remains automatic.

## Re-running a stage

- **Whole run:** re-run the workflow from the Actions tab. Images reuse the same tag, candidate
  builds reuse their caches, `publish-dist` uses `--skip-existing`, and Helm converges. The version
  gate still rejects an already-published Maven version; a partial publication requires checking
  the repository before attempting another release.
- **One stage:** "Re-run failed jobs" replays the failed job and everything after it. The image tag is
  recomputed from the same commit, so it stays identical.
- **Prod only:** re-running `promote-prod` promotes the same `main-<sha>` tag again.

## Deploying by hand

When CD is down, the local path is the same one CD drives:

```bash
TAG="main-$(git rev-parse --short HEAD)"
./temporal/stgn/upgrade.sh "$TAG"
./driver/stgn/upgrade.sh "$TAG"      # and assigner, executor, meter
./auth/apikey/stgn/upgrade.sh "$TAG" # and auth/forward, auth/bearer
./agent/hive/stgn/upgrade.sh "$TAG"
./examples/test.sh stgn
# Promote the CLI and the deps buckets. `stable` names the version, so it ships what stgn was
# verified with rather than whatever stgn points at by then.
./tool/deploy.sh stable --version "$(curl -fsSL \
  https://packages.jetbrains.team/files/p/fed/fedor/ifed/tool/stgn/latest.txt)"
./driver/prod/upgrade.sh "$TAG"      # same order as above
./examples/test.sh prod
```

`./script/ci/affected.sh <base-sha>` prints which of those are actually needed.

Hosted API gateway deployment scripts are supplied by the optional private deployment overlay.

## Secrets, vars and IAM

CD uses four GitHub environments, all restricted to the `main` branch with automatic deployment
and no required reviewers or wait timer:

| Environment | Jobs | Credentials |
|-------------|------|-------------|
| `artifacts` | stage candidates, build images | `GCP_ARTIFACTS_SERVICE_ACCOUNT_EMAIL`, `GCP_ARTIFACTS_WORKLOAD_IDENTITY_PROVIDER`; registry writer and staging-bucket writer, no cluster or secret access |
| `staging` | deploy and verify staging | `GCP_STAGING_SERVICE_ACCOUNT_EMAIL`, `GCP_STAGING_WORKLOAD_IDENTITY_PROVIDER`; staging-only Kubernetes rights and secret access; staging CLI upload token and CLI test credentials |
| `publishing` | publish verified libraries | Python/Maven upload credentials and a file-repository publication token; no GCP identity |
| `production` | promote and verify production | `GCP_PRODUCTION_SERVICE_ACCOUNT_EMAIL`, `GCP_PRODUCTION_WORKLOAD_IDENTITY_PROVIDER`; production-only Kubernetes rights and secrets, production-bucket writer, staging-bucket reader, stable CLI token and CLI test credentials |

Each GCP identity's Workload Identity provider requires the exact repository, `refs/heads/main`,
and environment-specific OIDC subject. `infra/cd` provisions three service accounts and these
bindings. Deployment accounts have `roles/container.clusterViewer` for connection metadata;
Kubernetes ClusterRoleBindings grant rights in their respective cluster only. No account receives
project-wide `roles/container.admin`. The artifact publisher can write the image repository and
staging dependencies but cannot access either cluster or deployment secrets.

Repository secrets `UV_INDEX_USERNAME` / `UV_INDEX_PASSWORD` are read-only package-index
credentials for version checks, installed-wheel tests, image builds, and example verification.
Upload credentials `UV_PUBLISH_USERNAME` / `UV_PUBLISH_PASSWORD` and
`SPACE_MAVEN_USERNAME` / `SPACE_MAVEN_PASSWORD` belong only to `publishing`.
`FEDOR_PUBLISH_TOKEN` is environment-scoped; use separately scoped tokens for the staging CLI,
library publication, and stable CLI. `IFED_CI_CREDENTIALS` belongs to staging and production.
Keep the existing devcontainer account variables separate from the CD identities.

Credentials reach scripts through `env`, are written with private permissions, and are removed
unconditionally. `id-token: write` exists only on jobs that authenticate to GCP.

### Provisioning and secret-name migration

Run `bash script/infra/migrate-secret-names.sh` first. It copies payloads and IAM bindings to
`ifed-<env>-<component>`, verifies bytes, refuses to overwrite a different existing payload,
and retains all old secrets. Deployment scripts now read:

```
ifed-stgn-temporal-postgres-password   ifed-prod-temporal-postgres-password
ifed-stgn-grafana-admin                ifed-prod-grafana-admin
ifed-stgn-session-signing-key          ifed-prod-session-signing-key
ifed-stgn-oauth-credentials            ifed-prod-oauth-credentials
```

Terraform retains the legacy Temporal and Grafana resources. Import the copied secrets into each
environment's initialized Terraform state before applying the canonical resource definitions:

```bash
# Run from infra with the corresponding environment backend initialized.
ENV=stgn # repeat with prod
terraform import -var-file="$ENV/config.tfvars" \
  module.temporal_database.google_secret_manager_secret.postgres_password_canonical \
  "projects/jetbrains-fed-compute/secrets/ifed-$ENV-temporal-postgres-password"
terraform import -var-file="$ENV/config.tfvars" \
  google_secret_manager_secret.grafana_admin_canonical \
  "projects/jetbrains-fed-compute/secrets/ifed-$ENV-grafana-admin"
```

Then initialize/apply `infra/cd` (its GCS state is `ifed-tfstate/cd`),
and run `bash script/infra/configure-cd.sh`. The script creates GitHub environments, writes the
stage-specific account/provider variables, and installs a binding in each target cluster using
an isolated kubeconfig. Populate the scoped secrets above before enabling the new workflow. Remove repository-level
publication tokens and CLI credentials after their environment-scoped copies are populated;
only the read-only package-index credentials remain available to CI.
Remove the old shared CD account's platform IAM grants only after the first successful run;
retain its unrelated devcontainer permissions. Delete legacy Secret Manager entries only after
both environments have rolled out and their consumers have been verified.

These steps need an authenticated GitHub administrator and a GCP administrator. Repository
changes alone do not create live environments, credentials, IAM grants, or copied secrets.

## See also

- [Helm](helm.md) — per-service deploy scripts and deployment order.
- [Prod promote](prod-promote.md) — the promote-from-staging model CD automates.
- [Tool channel](tool-channel.md) — CLI channel layout.
