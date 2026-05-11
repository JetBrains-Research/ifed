# Testing

[IFED](../../README.md) / [Docs](../README.md) / [Dev](README.md) / Testing

## Test layers

- **Unit tests** — `runTest {}` coroutine scope, `InprocServerEngineFactory`, filesystem-backed artifact storage.
- **Integration tests** — `@Testcontainers` with a real Temporal server and GCS emulator. Tests spin up full service stacks (driver, assigner, executor, AgentHive) and exercise end-to-end federated task flows.

## Running tests

```bash
# All tests
./gradlew test

# A specific test class
./gradlew :driver:server:test --tests "End2EndTest"
./gradlew :driver:server:test --tests "DriverTest"

# A single module's tests
./gradlew :executor:core:test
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

Temporal UI: [https://localhost:50007](https://localhost:50007) (self-signed cert; accept).

## Test buckets — small / big / performance

Three helper scripts at the repo root pick the scope:

```bash
./test-small.sh    # default — fast feedback, no @Tag("big") or @Tag("performance")
./test-big.sh      # adds @Tag("big") tests — slow correctness tests for full coverage
./test-perf.sh     # adds @Tag("performance") tests — benchmarks for measuring timings
```

Under the hood, the scripts pass `-Pbig` and/or `-Pperformance` to gradle,
which flips the corresponding `excludeTags(...)` guards in
`buildSrc/src/main/kotlin/kotlin-jvm.gradle.kts`. You can also invoke gradle
directly: `./gradlew test -Pbig` or, for a single suite,
`./gradlew :tool:test --tests "KotlinToolCommandTest" -Pbig`.

### What's tagged `big`

Slow tests that *do* assert correctness. Run them before pushing changes that
might affect the relevant surfaces.

- **Testcontainers integration tests** — anything that spins up real Temporal,
  GCS, or other Docker-backed services pays a multi-second per-method warm-up
  tax even for "trivial" assertions. Class-level `@Tag("big")` covers:
  - `:assigner:server` — `AssignerTest`, `AbortEndpointTest`, `LogIngestEndpointTest`.
  - `:driver:server` — `DriverTest`, `DriverAbortTest`, `PytorchDriverTest`,
    `MultiDatasetPytorchDriverTest`, `PytorchSandboxEnvVarIntegrationTest`.
  - `:artifactStorage:gcp:client` — `GcsStorageTest`.
- **Dockerized Linux-on-macOS isolation** — `:engine:sandbox:isolation:linux` `LinuxOnMacOsProcessIsolationTest` runs the full Linux namespace/seccomp suite inside a privileged container so a macOS dev can validate sandbox isolation changes locally before pushing.
- **CLI end-to-end tests** — `:tool` `KotlinToolCommandTest` and `PytorchToolCommandTest` (except the `new, test, run, view` smoke in each, which stays in the small run). These fork `kotlinc` / the pytorch venv and dominate `:tool:test` wall time.

### What's tagged `performance`

Micro-benchmarks that print timing numbers; assertions are weak or absent.
Run them when you want to *measure* performance, not as routine regression
coverage. For cleaner numbers, filter to perf-only with
`./test-perf.sh --tests "*PerformanceTest"` to skip the rest of the suite.

- `:driver:server` — `PerformanceTest` (full federated stack)
- `:executor:core` — `ServerPerformanceTest`
- `:engine:kotlin:agent` — `AgentPerformanceTest`
- `:engine:pytorch:agent` — `PytorchAgentPerformanceTest`
- `:engine:factory:sandbox:server` — `SandboxServerPerformanceTest`
- `:engine:factory:sandbox:agent` — `SandboxAgentPerformanceTest`

### When to add each tag

- `@Tag("big")` — your test takes more than a few seconds, hits Docker/Testcontainers, or forks a compiler. It still asserts correctness; you just don't want it on the default path.
- `@Tag("performance")` — your test prints numbers (rate, latency, throughput) without strong assertions and exists to be eyeballed during perf work.
- *(no tag)* — your test runs in under a few seconds and asserts correctness.

## Test layering preference

Prefer unit + tool tests over driver E2E. The driver E2E is the slowest layer and exercises Temporal containers; unit tests on the engine factories and `tool/`-level tests cover most behavior at lower cost.

## See also

- [Build](build.md) — `./gradlew build -x test`.
- [Engine factories](engine-factories.md) — Inproc factory used in unit tests.
- [Tools](tools.md) — Agent Hive (used by integration tests).
