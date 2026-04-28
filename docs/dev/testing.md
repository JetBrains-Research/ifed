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
