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

5. Run the task and download its `result.state` artifact to a directory:

   ```bash
   java -jar tool/build/libs/tool-1.0.0-all.jar task run .tmp/mytask --server http://localhost:15080 --output .tmp/mytask/results
   ```

6. Open the Temporal UI (via the api-gateway):
   - [http://localhost:15080/temporal](http://localhost:15080/temporal) — no login locally (`IFED_AUTH_DISABLED=true`).

## Build commands

```bash
# Build all services (no tests)
./gradlew build -x test

# Build the tool fat JAR
./gradlew :tool:shadowJar

# Build everything that needs the PyTorch native libs (downloads libtorch)
./gradlew :engine:pytorch:agent:copyLibtorchDeps
```

`./gradlew buildPytorchWheels` builds only the platform-independent SDK and server ABI
wheels, including on hosts without a supported native bridge. Use
`./gradlew buildPytorchAgentAbiWheel` for the host's native ABI wheel. Tool tests that need
local wheel packages depend on both targets.

Linux Python embedding bridges for the executor and meter use
[`compile-python-bridge.sh`](../../script/native/compile-python-bridge.sh) in both Gradle and
Docker builds. Gradle retries missing-image pulls up to three times and caches each library
as a separate output. Both bridges resolve libpython at runtime.

### PyTorch agent bridge: Rust toolchain

Building the PyTorch agent bridge now requires a **Rust/cargo toolchain** on the build host. The bridge links the HuggingFace `tokenizers` FFI staticlib, which CMake fetches and compiles via FetchContent + cargo. Install it from [rustup.rs](https://rustup.rs), or rely on the bridge Dockerfiles — they already include the toolchain.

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
- [Tools](tools.md) — Agent Hive.
