# Agent SDK

[IFED](../../README.md) / [Docs](../README.md) / [Dev](README.md) / Agent SDK

The agent SDK is the JVM API a host application (e.g., the IDE) uses to push typed data into IFED datasets and run the federated client.

## `@Dataset` annotation

Annotate a data class with `@Dataset` to declare it as a typed dataset:

```kotlin
import org.jetbrains.ifed.dataset.api.Dataset

@Dataset(name = "UserActions")
data class UserAction(
  val action: String,
  val count: Int,
  val timestamp: Long,
)
```

Parameters:

| Parameter      | Type   | Default | Description                                                  |
|----------------|--------|---------|--------------------------------------------------------------|
| `name`         | string | —       | Dataset name (also used as directory name on disk).          |
| `maxSizeBytes` | long   | `-1`    | Max total size on disk (`-1` = use global default).          |
| `maxAgeHours`  | long   | `-1`    | Max age of records in hours (`-1` = use global default).     |

Schema version is computed automatically from the field names and types — no manual versioning.

## Writing records

Open a writer via `agent.dataset<T>()`:

```kotlin
val dataset = agent.dataset<UserAction>()

dataset.write(UserAction(action = "click", count = 5, timestamp = System.currentTimeMillis()))
dataset.write(UserAction(action = "scroll", count = 12, timestamp = System.currentTimeMillis()))
```

The dataset is reusable — call `write()` as needed. Retention (`maxSizeBytes`, `maxAgeHours`) is enforced asynchronously in the background.

## Reading from a plan

In `Plan.kt`, declare a matching record class following the `<Name>Record` convention:

```kotlin
data class UserActionsRecord(val action: String, val count: Int, val timestamp: Long)

fun federate(state: ServerState, data: Sequence<UserActionsRecord>): ServerState {
  val totalClicks = data.filter { it.action == "click" }.sumOf { it.count }
  return ServerState(state.weights.map { it + totalClicks })
}
```

`UserActionsRecord` → dataset name `UserActions`, matching the agent-side `@Dataset(name = "UserActions")`. At runtime:

- Field names and types are validated strictly.
- Missing required fields produce a clear error (with a suggestion).
- Type mismatches are rejected.
- Extra fields in the dataset are ignored.
- Fields with default values in the plan record class are optional.

## Storage backend

Datasets are stored under the agent's store directory, one subdirectory per dataset, one further level per version. The native format is Chronicle Queue ([`dataset/chronicleQueue/`](../../dataset/chronicleQueue/)). Each version directory contains the records plus a metadata file (schema, write timestamps, retention markers).

`ifed data list <store>` and `ifed data info <store>/<dataset>` work against this layout. See [CLI: data](../cli/data.md).

## Maven publishing

The agent SDK and its transitive project dependencies publish to JetBrains Space. Configuration lives in [`agent/core/build.gradle.kts`](../../agent/core/build.gradle.kts).

Credentials via env vars or `gradle.properties`:

```bash
export SPACE_MAVEN_USERNAME="your-username"
export SPACE_MAVEN_PASSWORD="your-password"
```

Or:

```properties
# gradle.properties
space.maven.username=your-username
space.maven.password=your-password
```

To publish:

```bash
./gradlew publish
```

Publishing requires write access to the IntelliJ Space repository.

## See also

- [Kotlin datasets](../tasks/kotlin/datasets.md) — task-writer side.
- [Kotlin engine](kotlin-engine.md) — how plans consume the SDK output.
- [CLI: data](../cli/data.md) — inspecting stores.
- [Build](build.md) — publish-related Gradle tasks.
