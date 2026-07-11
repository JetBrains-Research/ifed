# Module conventions

[IFED](../../README.md) / [Docs](../README.md) / [Dev](README.md) / Module conventions

These conventions are enforced informally — there is no linter. Stick to them so cross-module refactors stay predictable.

## Module tree: leaves only hold sources

Modules form a tree; **source files live only in leaf modules**:

```text
service/
  ├── api/http/src/       # HTTP API types (@NoArg data classes)
  ├── api/temporal/src/   # Temporal workflow/activity interfaces
  ├── client/src/         # Client implementation
  ├── core/src/           # Workflow/activity implementations
  └── server/src/         # HTTP server + Temporal worker entry point
```

Inner nodes (`service/`, `service/api/`) are pure aggregation — Gradle subproject containers, no `src/`.

## Package naming

`org.jetbrains.ifed.{module.path}` where `module.path` follows the directory structure.

Example: `executor/api/http` → `org.jetbrains.ifed.executor.api.http`.

Proto messages add the suffix `proto`:

`executor/api/proto/AggregateRequest.proto` → `org.jetbrains.ifed.executor.api.proto.AggregateRequest`.

Do **not** use filesystem packages; declare packages only in file headers.

## Gradle convention plugin

Every `build.gradle.kts` should include:

```kotlin
plugins {
  id("buildsrc.convention.kotlin-jvm")
}
```

The plugin (`buildSrc/src/main/kotlin/kotlin-jvm.gradle.kts`) provides:

- Java 17 toolchain.
- gRPC BOM (1.65.1) for version alignment with Temporal SDK.
- `@NoArg` annotation support (auto-generates default constructors).
- Unique JAR names derived from Gradle path (`:driver:server` → `driver-server-1.0.0.jar`).
- JUnit Platform + Testcontainers reuse.

## Temporal data classes

Data classes for Temporal API must be `@NoArg`-annotated and have a default constructor that fills all fields with defaults — but **fields themselves cannot have default values**:

```kotlin
@NoArg
data class WorkflowTask(
  val population: Population,
  val engine: ComputationEngine,
  val workDir: String,
)
```

The `@NoArg` plugin generates the no-arg constructor; the user-visible primary constructor stays defaultless. This is needed because Temporal's reflection-based deserializer requires the no-arg constructor but the data classes also serve as request/response types where defaultless ensures call sites pass every field explicitly.

## Environment configuration

Each service has `config.{env-type}.env`:

| Env-type | Purpose                                                                |
|----------|------------------------------------------------------------------------|
| `docker` | Services communicating on the Docker internal network.                 |
| `dev`    | Services running locally OR in Docker but communicating with external endpoints. |
| `prod`   | Kubernetes / Helm — values in `{service}/stgn/values.yaml` or `{service}/prod/values.yaml` under `env:`. |

## Docker

- Dockerfiles live inside each service's project folder (next to `build.gradle.kts`).
- Every service container exposes `8000` internally.
- Host port: `1500X` for Docker, `5500X` for local-dev (see [ports](ports.md)).

## See also

- [Build](build.md) — Gradle commands and IntelliJ run configs.
- [Ports](ports.md) — port plan.
- [Architecture](architecture.md) — service tree.
