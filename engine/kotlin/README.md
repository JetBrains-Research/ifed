# Kotlin Engine

Kotlin-based execution engine for federated learning using pre-compiled JAR plans.

## Features

- **JAR-Only Plans**: Only accepts pre-compiled JVM bytecode in JAR format
- **Agent Engine**: Executes `federate` functions on agent side
- **Server Engine**: Executes `prepare`/`aggregate`/`finalize` functions on server side
- **Type-Safe Dataset Mapping**: Automatically maps dataset records to Kotlin data classes
- **Client-Side Compilation**: All code compiled and validated before deployment

## Architecture

```
┌─────────────────────────────────────┐
│     Client Side (Trusted)            │
│                                      │
│  Kotlin Source → kotlinc → JAR      │
│                                      │
└──────────────────┬───────────────────┘
                   │
                   ▼ (JAR bytecode)
┌─────────────────────────────────────┐
│     Server Side (Execution)          │
│                                      │
│  PlanLoader → BytecodeClassLoader   │
│       ↓                              │
│  AgentEngine / ServerEngine         │
│                                      │
└─────────────────────────────────────┘
```

## Components

### KotlinAgentEngine

Executes federated learning on agent side:

```kotlin
fun federate(state: ModelState, dataset: Sequence<DataRecord>): ModelState {
    // Train model on local data
    return updatedState
}
```

### KotlinServerEngine

Manages server-side operations:

```kotlin
// Split server state for agents
fun prepare(serverState: ServerState): Pair<AgentState, IntermediateState>

// Aggregate agent results
fun aggregate(checkpoints: Sequence<AgentState>): AggregatedState

// Update server state
fun finalize(aggregated: AggregatedState, intermediate: IntermediateState): ServerState
```

### PlanLoader

Loads and validates JAR plans:
- Validates JAR format (rejects scripts and class files)
- Loads all classes from JAR via custom ClassLoader
- Provides function lookup with full type information

## Usage

### 1. Write Plan

```kotlin
// Plan.kt
import kotlinx.serialization.Serializable

@Serializable
data class State(val value: Double)

@Serializable
data class Record(val x: Double)

fun federate(state: State, data: Sequence<Record>): State {
    return State(data.sumOf { it.x })
}
```

### 2. Compile to JAR

```bash
kotlinc Plan.kt -d plan.jar -cp /path/to/kotlinx-serialization.jar
```

### 3. Use in Engine

```kotlin
val context = FederateContext(
    plan = ByteString(File("plan.jar").readBytes()),
    input = inputPath,
    output = outputPath,
    datasets = mapOf("data" to dataset)
)

KotlinAgentEngine().federate(context)
```

## Dataset Mapping

The engine automatically maps dataset records to Kotlin data classes:

```kotlin
@Serializable
data class TrainingRecord(
    val features: List<Double>,
    val label: Double,
    val weight: Double = 1.0  // Optional with default
)

fun federate(state: State, data: Sequence<TrainingRecord>): State {
    val weighted = data.sumOf { it.label * it.weight }
    return State(weighted)
}
```

### Features:
- **Required fields**: Must be present in dataset
- **Optional fields**: Use Kotlin default values if missing
- **Type validation**: Helpful error messages for mismatches
- **Similar field suggestions**: Uses Levenshtein distance for typos
- **Extra fields**: Ignored by default

## Testing

```bash
./gradlew :engine:kotlin:test
```

Test suites:
- **AgentEngineTest**: 11 tests for dataset mapping and federate execution
- **ServerEngineTest**: 5 tests for prepare/aggregate/finalize workflow
- **BytecodePlanTest**: 2 tests for JAR compilation and format validation

## Performance

| Metric | Value |
|--------|-------|
| First execution | ~100ms |
| Subsequent executions | ~100ms |
| Plan size | Small (bytecode only) |
| Compilation | None (pre-compiled) |

## Requirements

- Kotlin stdlib
- Kotlin reflection
- kotlinx-serialization (ProtoBuf)
- Apache Commons Text (similarity matching)

## Best Practices

1. **Compile on CI/CD** for reproducible builds
2. **Version plans** to track changes
3. **Validate JARs** before deployment
4. **Use @Serializable** on all data classes
5. **Test locally** with `kotlinc` before deployment

## Dependencies

```kotlin
dependencies {
    implementation("org.jetbrains.kotlin:kotlin-stdlib")
    implementation("org.jetbrains.kotlin:kotlin-reflect")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-protobuf")
    implementation("org.apache.commons:commons-text:1.10.0")
}
```
