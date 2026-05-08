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

## Heavy tests

Tests tagged `@Tag("heavy")` are excluded from normal runs to keep `./gradlew test` fast. Enable them with `-Pinclude.heavy`.

What's tagged heavy:

- **Performance benchmarks** — micro-benchmarks that print timings rather than assert correctness. Files: `:driver:server` `PerformanceTest`, `:executor:core` `ServerPerformanceTest`, `:engine:kotlin:agent` `AgentPerformanceTest`, `:engine:pytorch:agent` `PytorchAgentPerformanceTest`, `:engine:factory:sandbox:server` `SandboxServerPerformanceTest`, `:engine:factory:sandbox:agent` `SandboxAgentPerformanceTest`.
- **Dockerized Linux-on-macOS isolation** — `:engine:sandbox:isolation:linux` `LinuxOnMacOsProcessIsolationTest` runs the full Linux namespace/seccomp suite inside a privileged container so a macOS dev can validate sandbox isolation changes locally before pushing.
- **CLI end-to-end tests** — `:tool` `KotlinToolCommandTest` and `PytorchToolCommandTest` (except the `new, test, run, view` smoke in each, which stays in the default run). These fork `kotlinc` / the pytorch venv and dominate `:tool:test` wall time.

```bash
# Run only the smoke suite (default — heavy tests skipped)
./gradlew test

# Run everything including heavy tests
./gradlew :engine:pytorch:agent:copyLibtorchDeps    # first time only, for PyTorch heavy tests
./gradlew test -Pinclude.heavy

# Run a specific heavy test file
./gradlew :driver:server:test --tests "PerformanceTest" -Pinclude.heavy
./gradlew :tool:test --tests "KotlinToolCommandTest" -Pinclude.heavy
./gradlew :engine:sandbox:isolation:linux:test --tests "LinuxOnMacOsProcessIsolationTest" -Pinclude.heavy
```

Tag your own test as `heavy` if it takes more than a few seconds, hits an external service, runs a benchmark, or otherwise should not block `./gradlew test`.

## Test layering preference

Prefer unit + tool tests over driver E2E. The driver E2E is the slowest layer and exercises Temporal containers; unit tests on the engine factories and `tool/`-level tests cover most behavior at lower cost.

## See also

- [Build](build.md) — `./gradlew build -x test`.
- [Engine factories](engine-factories.md) — Inproc factory used in unit tests.
- [Tools](tools.md) — Agent Hive (used by integration tests).
