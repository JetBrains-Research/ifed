# Testing

[IFED](../../README.md) / [Docs](../README.md) / [Dev](README.md) / Testing

## Test layers

- **Unit tests** — `runTest {}` coroutine scope, `InprocServerEngineFactory`, filesystem-backed artifact storage.
- **Integration tests** — `@Testcontainers` with a real Temporal server and GCS emulator. Tests spin up full service stacks (driver, assigner, executor, AgentHive) and exercise end-to-end federated task flows. These are tagged `@Tag("docker")` and excluded by default (see below).

## Test tiers

`./gradlew test` runs the fast tier by default. Excluded unless opted in:

- `@Tag("docker")` — Testcontainers tests (need Docker). Opt in with `-Pinclude.docker`.
- `@Tag("slow")` — heavy non-Docker tests (full CLI runs + libtorch/kotlinc compile). Opt in with `-Pinclude.slow`.
- `@Tag("performance")` — benchmarks. Opt in with `-Pinclude.performance`.
- `@Tag("pytorch")` PyTorch E2E in `driver:server` — opt in with `-Pinclude.pytorch`.

The root `./test.sh` runs the complete suite.

```bash
# Fast tier (default) — Docker-free: unit + non-Docker tests
./gradlew test
./test.sh --fast              # equivalent

# Full suite — Kotlin (incl. Docker + PyTorch E2E) + Python SDK + examples
./test.sh

# Opt into the heavy tiers manually
./gradlew test -Pinclude.docker -Pinclude.pytorch

# A specific test class
./gradlew :driver:server:test --tests "DriverTest" -Pinclude.docker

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

## Performance tests

Performance tests are excluded from normal runs. Enable with `-Pinclude.performance`.

```bash
# In-process executor activities (no sandbox, no Docker)
./gradlew :executor:core:test --tests "ServerPerformanceTest" -Pinclude.performance

# Sandbox executor activities (no Docker)
./gradlew :engine:factory:sandbox:server:test --tests "SandboxServerPerformanceTest" -Pinclude.performance

# In-process Kotlin agent (no Docker)
./gradlew :engine:kotlin:agent:test --tests "AgentPerformanceTest" -Pinclude.performance

# Sandbox Kotlin agent (no Docker)
./gradlew :engine:factory:sandbox:agent:test --tests "SandboxAgentPerformanceTest" -Pinclude.performance

# PyTorch agent (native libs needed)
./gradlew :engine:pytorch:agent:copyLibtorchDeps    # first time only
./gradlew :engine:pytorch:agent:test --tests "PytorchAgentPerformanceTest" -Pinclude.performance

# Full system end-to-end (Docker required)
./gradlew :driver:server:test --tests "PerformanceTest" -Pinclude.performance

# All performance tests at once
./gradlew :engine:pytorch:agent:copyLibtorchDeps
./gradlew test -Pinclude.performance
```

## Test layering preference

Prefer unit + tool tests over driver E2E. The driver E2E is the slowest layer and exercises Temporal containers; unit tests on the engine factories and `tool/`-level tests cover most behavior at lower cost.

## See also

- [Build](build.md) — `./gradlew build -x test`.
- [Engine factories](engine-factories.md) — Inproc factory used in unit tests.
- [Tools](tools.md) — Agent Hive (used by integration tests).
