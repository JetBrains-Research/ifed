# Build

[IFED](../../README.md) / [Docs](../README.md) / [Dev](README.md) / Build

## Quick start with IntelliJ IDEA

1. Install Gradle, then at the repo root:

   ```bash
   gradle wrapper
   ```

2. Build the tool fat JAR:

   ```bash
   ./gradlew :tool:shadowJar
   ```

3. Run all services in Docker via the IntelliJ run configurations:
   - **`Cleanup [docker]`** — tear down containers.
   - **`All [docker]`** — start all services.

4. Create a task locally:

   ```bash
   java -jar tool/build/libs/tool-1.0.0-all.jar task kotlin .tmp/mytask
   ```

5. Run the task:

   ```bash
   java -jar tool/build/libs/tool-1.0.0-all.jar task run .tmp/mytask --server http://localhost:50004 --out .tmp/mytask/result.state
   ```

6. View the result:

   ```bash
   java -jar tool/build/libs/tool-1.0.0-all.jar task view .tmp/mytask .tmp/mytask/result.state
   ```

7. Open the Temporal UI:
   - [https://localhost:50007](https://localhost:50007) — HTTPS with self-signed cert; accept the warning.

## Build commands

```bash
# Build all services (no tests)
./gradlew build -x test

# Build the tool fat JAR
./gradlew :tool:shadowJar

# Build everything that needs the PyTorch native libs (downloads libtorch)
./gradlew :engine:pytorch:agent:copyLibtorchDeps
```

## Generate TLS certificates

Required before running any service that talks to Temporal:

```bash
cd temporal && ./generate_certs.sh
```

Self-signed certificates land in `temporal/certs/`. See [TLS](../deploy/tls.md).

## Publishing the agent SDK

```bash
./gradlew publish
```

Configuration in `agent/core/build.gradle.kts`. See [agent SDK](agent-sdk.md).

## See also

- [Module conventions](module-conventions.md) — Gradle convention plugin.
- [Testing](testing.md) — test commands.
- [Ports](ports.md) — what ports the running services use.
- [Tools](tools.md) — TFF tools, Agent Hive.
