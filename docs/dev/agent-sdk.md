# Agent SDK

[IFED](../../README.md) / [Docs](../README.md) / [Dev](README.md) / Agent SDK

The agent SDK is the JVM API a host application (e.g., the IDE) uses to push typed data into IFED datasets and run the federated client.

## Add as a dependency

The SDK publishes to the JetBrains Space `intellij-dependencies` repository as a shadowed fat jar with all transitive runtime dependencies bundled. Coordinates: `org.jetbrains.ifed.agent.factory:agent-factory:<version>`. The current version lives in [`agent/VERSION`](../../agent/VERSION).

### Gradle (Kotlin DSL)

```kotlin
repositories {
  maven("https://packages.jetbrains.team/maven/p/ij/intellij-dependencies")
}

dependencies {
  implementation("org.jetbrains.ifed.agent.factory:agent-factory:2.0.27")
}
```

### Gradle (Groovy)

```groovy
repositories {
  maven { url 'https://packages.jetbrains.team/maven/p/ij/intellij-dependencies' }
}

dependencies {
  implementation 'org.jetbrains.ifed.agent.factory:agent-factory:2.0.27'
}
```

### Maven

```xml
<repositories>
  <repository>
    <id>jetbrains-intellij-dependencies</id>
    <url>https://packages.jetbrains.team/maven/p/ij/intellij-dependencies</url>
  </repository>
</repositories>

<dependencies>
  <dependency>
    <groupId>org.jetbrains.ifed.agent.factory</groupId>
    <artifactId>agent-factory</artifactId>
    <version>2.0.27</version>
  </dependency>
</dependencies>
```

The shadowed jar excludes IntelliJ-platform-provided groups (`org.jetbrains.kotlin`, `org.jetbrains.kotlinx`, `org.slf4j`, `ch.qos.logback`, `net.java.dev.jna`) — bring those in yourself if your runtime doesn't already provide them.

JNA is excluded for a hard reason, not just size: its `jnidispatch` native can only be loaded by one classloader per process, and the IDE loads it at startup from `jna.boot.library.path` with `jna.nosys`/`jna.noclasspath` set. A second copy inside the plugin classloader can then never link, and every JNA user in the agent (oshi in `CpuAwareSystemLoadDetector` and `CapabilityCollector`, Chronicle's posix/affinity helpers) fails with `UnsatisfiedLinkError: Unable to locate JNA native support library`. The bundled oshi binds to whichever JNA the host provides — the IntelliJ platform ships 5.19.1 in its core classloader, and `agent/core`'s oshi version is kept in sync with the platform's.

## Obtain an agent

`agent` is an [`AgentApi`](../../agent/api/src/main/kotlin/AgentApi.kt) instance — your application's handle into the IFED control plane. Create one with `AgentFactory.create(config)`:

```kotlin
import org.jetbrains.ifed.agent.factory.AgentConfig
import org.jetbrains.ifed.agent.factory.AgentFactory
import org.jetbrains.ifed.population.Version
import kotlinx.coroutines.runBlocking
import java.nio.file.Path

val agent = runBlocking {
  AgentFactory.create(
    AgentConfig(
      serverEndpoint = "https://your-ifed-server",
      population = "/",
      version = Version.parse("1.0.0"),
      cacheDir = Path.of(System.getProperty("user.home"), ".ifed"),
    )
  )
}

agent.start()                  // begin polling the server for matched iterations
// ... use agent.dataset<T>() to push records while your app runs ...
agent.close()                  // on application shutdown
```

`AgentFactory.create` is `suspend` because it resolves native dependencies and runs engine diagnostics on first call, so wrap it in a coroutine context. The returned `AgentApi` is `AutoCloseable` — `use { }` it or call `close()` when your application shuts down.

### Configuration

`AgentConfig` has four required fields; everything else has a default. Sandbox resource limits apply to the engine worker subprocess, not the host app. Source of truth: [`AgentConfig`](../../agent/factory/src/main/kotlin/AgentFactory.kt).

| Field                          | Default              | Description |
|--------------------------------|----------------------|-------------|
| `serverEndpoint`               | —                    | URL of the IFED server the agent polls. **Required.** |
| `population`                   | —                    | Path-like routing key the server uses to match this agent to task populations (`"/"` is the root). **Required.** |
| `version`                      | —                    | Semver string identifying this participant; the server uses it for plan/agent compatibility matching. **Required.** |
| `cacheDir`                     | —                    | Writable directory for plan downloads, native bridges, and per-iteration task work dirs. **Required.** |
| `retryDelay`                   | `1s`                 | Backoff between failed server polls. |
| `datastoreDir`                 | `cacheDir/datastore` | Where the local typed-record store (Chronicle Queue) is rooted. Override to put dataset records on a different disk than the cache. |
| `memoryLimitMb`                | `1024`               | Total budget for one worker, in MiB. Enforced by delegated Linux cgroups; advisory on macOS and Linux without delegation. |
| `cpuLimit`                     | `1`                  | Max CPU cores the worker may use. |
| `pidsLimit`                    | `128`                | Max OS processes/threads the worker may spawn. Mostly relevant under tight container limits. |
| `workerCount`                  | `1`                  | Number of long-lived worker subprocesses kept warm. Increase only if you expect overlapping iterations. |
| `workerIdleTimeout`            | `10 minutes`         | After this idle period a warm worker is shut down and respawned on the next iteration. |
| `datasetRetentionFrequency`    | `100`                | Run dataset retention every N record writes (amortizes the cleanup cost). |
| `datasetRetention`             | unlimited            | Default `RetentionPolicy` (`maxSizeBytes`, `maxAge`, `maxWriteRpm`) applied to datasets that don't override on `@Dataset`. |
| `historyMaxSizeBytes`          | `100 MB`             | Cap on the local task-history dataset (records of past iterations the agent participated in). |
| `historyMaxAgeDays`            | `7`                  | Max age of task-history records. |
| `supervisor`                   | `null`               | If set to a `CpuAwareSystemLoadDetectorConfig`, the agent samples system-wide CPU load (via oshi, excluding its own worker processes) and pauses polling when the host is busy. Useful when IFED shares a machine with interactive workloads. When the CPU counters cannot be read the agent logs a warning and runs without the scheduler instead of failing to start. |
| `allowPytorchCuda`             | `false`              | If `true`, the agent may download and run the CUDA-enabled libtorch variant on Linux. macOS MPS works regardless of this flag. |
| `shareLog`                     | `false`              | If `true`, stream agent logs to the server so they show up in `ifed task logs <task-id>`. |
| `shareLogLevel`                | `"INFO"`             | Minimum logback level forwarded when `shareLog=true`. |
| `shareLogToken`                | `null`               | Bearer token presented to the server for log uploads. Required only when the server enforces auth. |
| `resourceClassLoader`          | SDK classloader      | Override when running under an isolated classloader (e.g., an IntelliJ plugin) so the SDK can resolve bundled native-bridge resources from the right artifact. |

`memoryLimitMb` is the only memory configuration setting. All budgets are per
worker and derive automatically from it: one quarter for JVM heap, one sixteenth
for direct buffers, and half of the heap for materialization. The default total
of 1024 MiB gives 256 MiB heap, 64 MiB direct buffers, and a 128 MiB materialization
budget. The remaining capacity leaves room for native tensors, libraries,
metaspace, and stacks. The materializer checks array
sizes and estimated live memory before allocation, including growth copies, row
masks, retained strings, and UTF-8 encoding scratch. It also caps the combined
serialized input datasets before native training. This estimate does not bound
reader-owned objects, model activations, generated datasets, or GPU memory.

The defaults leave 704 MiB outside the heap and direct-buffer caps. As a baseline,
a real macOS arm64 diagnostic worker running tiny Kotlin and PyTorch tasks peaked
at about 394 MiB RSS before this budget split and 387 MiB with the new defaults.
These are sampled smoke-test peaks, not a workload capacity guarantee. Larger
tasks need measurements of their own. Increasing `workerCount` multiplies the possible worker memory use;
the host application needs memory separately.

Diagnostics report `sandboxMemoryLimitMb`, `sandboxHeapMb`,
`sandboxDirectMemoryMb`, `sandboxMaterializationMb`, and
`sandboxMemoryLimitEnforced`. The final field is true only with a configured
Linux worker cgroup. JVM limits alone do not cap libtorch allocations.

Hive exposes the total through `IFED_SANDBOX_MEMORY_LIMIT_MB`.
Its existing total-budget default is half the detected system memory (minimum
512 MiB, fallback 1024 MiB); the other budgets derive from that total. Configure
explicit per-worker limits when multiple agents share a host.

Plans with SHA-256 checksums are cached for the agent's lifetime under
`cacheDir/executor`, with up to 512 MiB and 64 entries per agent. Least recently
used plans are evicted first; larger plans and plans without checksums are
downloaded for each attempt. Each attempt receives a separate copy, verified
against the checksum. Input state is downloaded afresh for every iteration.
Closing the agent deletes its plan cache.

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

Supported record fields are `Byte`, `Short`, `Int`, `Long`, `UByte`, `UShort`,
`UInt`, `Char`, `Float`, `Double`, `Boolean`, `String`, enums, and nullable forms.
Unsupported declarations (`ULong`, containers, arbitrary objects) fail when
`agent.dataset<T>()` constructs the writer, before opening dataset storage.

Storage preserves scalar widths and character code units. PyTorch uses the
following representations:

| Kotlin | PyTorch field |
|---|---|
| `Byte`, `Short`, `Int`, `Long` | `Integer(bits=8/16/32/64)` respectively |
| `UByte` | `Integer(bits=8, signed=False)` |
| `UShort`, `Char` | `Integer(bits=32)` |
| `UInt` | `Integer(bits=64)` |
| `Float`, `Double` | `Float(bits=32/64)` respectively |
| `Boolean`, `String` | `Boolean()`, `String()` |
| Enum | `Categorical()` |

`Char` becomes its UTF-16 code unit, not a Unicode code point. Enum IDs start at
zero in declaration order. Keep that order consistent across agents and task
code; no SDK vocabulary is required or checked. Nullable fields retain a separate
null mask, so null differs from zero, false, and an empty string.

Deploy updated readers before writing the new scalar variants. Existing supported
records remain readable. Correct unsigned schemas and categorical enum schemas
produce new dataset versions; existing records are not reinterpreted.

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

The agent SDK and its transitive project dependencies publish to JetBrains Space. Configuration lives in [`agent/factory/build.gradle.kts`](../../agent/factory/build.gradle.kts).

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
