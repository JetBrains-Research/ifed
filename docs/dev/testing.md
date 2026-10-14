# Testing

[IFED](../../README.md) / [Docs](../README.md) / [Dev](README.md) / Testing

## Test layers

- **Unit tests** — `runTest {}` coroutine scope, `InprocServerEngineFactory`, filesystem-backed artifact storage.
- **Integration tests** — `@Testcontainers` with a real Temporal server and GCS emulator. Tests spin up full service stacks (driver, assigner, executor, AgentHive) and exercise end-to-end federated task flows. These are tagged `@Tag("docker")` and excluded by default (see below).

## Heaviness tiers

Tests are grouped into exclusive tiers by what they cost to run. The tier is selected with
`-Pifed.tier=<tier>`; the convention plugin (`buildSrc/.../kotlin-jvm.gradle.kts`) maps it to a
JUnit tag expression and gates the heavy build prerequisites (uv venv, libtorch download/compile)
so the light tiers don't pay for them.

Tags name the **cost** a test adds, not the test itself — so an untagged test has *no* heavy
prerequisite and runs in the fastest tier.

| Tier (`-Pifed.tier`) | Tag selector | Contents | venv | libtorch | Docker |
|---|---|---|---|---|---|
| `tiny`   | `!pytorch & !sandbox & !slow & !docker` | pure unit + light I/O (temp files, embedded HTTP, in-memory Temporal) | no  | no  | no  |
| `small`  | `pytorch`                       | tests needing the uv venv and/or libtorch bridge | yes | yes | no  |
| `medium` | `sandbox`                       | sandbox / process-isolation tests        | no  | yes | no  |
| `big`    | `slow`                          | full-CLI end-to-end runs                 | yes | yes | no  |
| `huge`   | `docker`                        | Testcontainers (Temporal + GCS)          | yes | no  | yes |

Tag a test by the cost it adds: `@Tag("pytorch")` (uv venv / libtorch), `@Tag("sandbox")`
(spawns worker processes / OS isolation), `@Tag("slow")` (full CLI), `@Tag("docker")`
(Testcontainers). Tags work at method level too — e.g. a class of cheap parsing tests can tag
just the one method that compiles a real plan. **Untagged ⇒ `tiny`**, so a *new* test that
needs the venv/libtorch must be tagged `pytorch` or it will fail in `tiny` (and be skipped in
`small`).

`./gradlew test` with no tier runs everything **except** `docker` and `slow`
(i.e. `tiny`+`small`+`medium` combined) — the normal local/CI default.

The root `./test.sh` wraps the tiers; pass one or more flags (they run in sequence):

```bash
./test.sh --tiny                      # instant smoke check, no venv/libtorch/Docker
./test.sh --small                     # light I/O + PyTorch (uv venv + libtorch)
./test.sh --medium                    # sandbox / process isolation
./test.sh --big                       # slow full-CLI end-to-end
./test.sh --sdk                       # Python SDK tests, no Docker
./test.sh --huge                      # Docker tests + the smoke examples
./test.sh --tiny --small --medium --big --sdk --huge   # the whole suite

# Bare Gradle (everything but Docker + slow CLI)
./gradlew test

# A single tier on one module / one class
./gradlew :engine:sandbox:pool:test -Pifed.tier=medium
./gradlew :driver:server:test --tests "DriverTest" -Pifed.tier=huge
```

`--sdk` builds the native bridge, prepares the Python workspace, and runs the SDK suite. In CI it runs as an independent job on relevant PR changes, reusing cached native libraries when their build inputs match.

To check Python packaging on your machine without Docker:

```bash
make -C engine/pytorch/python clean-dist wheels-pure wheel-native-host
make -C engine/pytorch/python test-wheels
```

To test Python-only changes against the SDK's pinned, published agent ABI wheel:

```bash
make -C engine/pytorch/python clean-dist wheels-pure
IFED_TEST_PUBLISHED_AGENT=1 make -C engine/pytorch/python test-wheels
```

The wheel check installs the IFED wheels into a temporary environment and runs two local
training iterations. By default all three wheels must be built locally; published-agent mode
fetches only the pinned agent ABI from the index. It uses the bundled native bridge, clears development
overrides, and checks the resulting model parameters. Only the host platform is tested.

`--huge` ends with the example suite, run as `examples/test.sh test simulation docker --smoke`:
the smoke set is `kotlin-counter` and `pytorch-text-session`, one example per engine, which is
also what the opt-in staging and production modes run. A plain `./examples/test.sh`
runs local tests and simulation.

The huge tier also tests recovery from a real Linux cgroup OOM kill. It runs on Linux or
macOS through Docker, using a privileged container with a private cgroup namespace and
the production agent entrypoint. The worker allocates native memory beyond its 512 MiB
limit; the test checks kernel OOM evidence, failure diagnostics, cleanup, and a successful
request in a replacement worker. Missing cgroup v2 enforcement fails the test.

```bash
./gradlew :engine:sandbox:isolation:linux:test \
  --tests '*LinuxWorkerOomRecoveryTest' -Pifed.tier=huge
```

## Local prerequisites

For docker-based integration tests:

1. Generate TLS certificates: `cd temporal && ./generate_certs.sh`.
2. Start IntelliJ run config `Infra [docker]` for external infra (Temporal + GCS emulator).
3. Start `Agents [dev]` for two agents with the [hive simulation config](../../agent/hive/src/main/resources/simulation.yaml).
4. Start the service you want to test:
   - `Assigner [dev]` for assignment logic.
   - `Executor [dev]` for aggregation logic.
   - `Driver [dev]` for driver logic.

Temporal UI: [https://localhost:55007](https://localhost:55007) (self-signed cert; accept).

## Test layering preference

Prefer unit + tool tests over driver E2E. The driver E2E is the slowest layer and exercises Temporal containers; unit tests on the engine factories and `tool/`-level tests cover most behavior at lower cost.

The five-source reader integration test creates inline, Parquet, HTTP Parquet, Safetensors, and IFED datastore fixtures locally and checks that their schemas, rows, and totals agree. It requires no deployed agents or external downloads:

```bash
./gradlew :agent:hive:test --tests "DataFormatsIntegrationTest"
```


## See also

- [Build](build.md) — `./gradlew build -x test`.
- [Engine factories](engine-factories.md) — Inproc factory used in unit tests.
- [Tools](tools.md) — Agent Hive (used by integration tests).
