# Kotlin Federated Task

This directory contains a federated learning task using the IFED Kotlin DSL engine.

## Dataflow

```
                           init()
                              │
                              ▼
                   ╔═══════════════════╗
           ┌──────►║   ServerState     ║
           │       ╚═════════╤═════════╝
           │                 │
           │            prepare()
           │                 │
           │       ┌─────────┴─────────┐
           │       ▼                   ▼
           │  ┌──────────┐       ┌──────────┐
           │  │AgentState│       │InterState│
           │  └─────┬────┘       └─────┬────┘
           │        │                  │
           │    ┌───┴────┐             │
           │    ▼        ▼             │
           │ federate() federate()     │
           │    │        │             │
           │    └───┬────┘             │
           │        ▼                  │
           │    aggregate()            │
           │        │                  │
           │        ▼                  │
           │  ┌──────────┐             │
           │  │AggrState │             │
           │  └────┬─────┘             │
           │       │                   │
           │       └─────────┬─────────┘
           │                 ▼
           │              finalize()
           │                 │
           │                 ▼
           │      ╔═══════════════════╗
           └──────║   ServerState'    ║───┐
(next iteration)  ╚═══════════════════╝   │
                              │           │
                           or done        │
                              │           │
                              ▼           │
                       ╔═══════════╗      │
                       ║  Result   ║◄─────┘
                       ╚═══════════╝
```

## Execution Stages (per iteration)

| Function      | Description                                                |
|---------------|------------------------------------------------------------|
| `init()`      | Creates initial ServerState (if not passed as a file)      |
| `prepare()`   | Splits ServerState into (AgentState, InterState)           |
| `federate()`  | Executes on each agent with local data, returns AgentState |
| `aggregate()` | Combines all AgentState results into AggrState             |
| `finalize()`  | Merges AggrState + InterState into new ServerState         |

## File Structure

| File                      | Purpose                                               |
|---------------------------|-------------------------------------------------------|
| `src/main/kotlin/Plan.kt` | Kotlin DSL plan (server & agent engines)              |
| `task.yaml`               | Task configuration (population, iterations, policies) |
| `simulation.yaml`         | Simulation agents configuration                       |
| `build.gradle.kts`        | Gradle build with ifed task shortcuts                 |
| `settings.gradle.kts`     | Gradle project settings                               |
| `README.md`               | This documentation                                    |

## Quick Start

```bash
# Run test() function from Plan.kt
./gradlew ifedTest

# Run task in simulated environment
./gradlew ifedSimulate

# Run task against staging server
./gradlew ifedStgn
```

Or using the ifed CLI directly:

```bash
ifed task test <task-name>
ifed task run <task-name>
ifed task run <task-name> --server URL
ifed task view <task-name> PATH
```

## Dataset Mapping

`federate()` receives datasets as `Sequence<Record>` parameters. Parameter names
map to dataset names in `task.yaml`. A single dataset parameter is auto-matched;
for multiple datasets use explicit names:

```kotlin
fun federate(state: AgentState, data1: Sequence<Record1>, data2: Sequence<Record2>): AgentState
```

## Virtual Datasets

Virtual datasets transform or generate data at training time using a
`companion object` with a `make()` function. Return `null` to filter (transformer)
or stop (generator).

### Transformer

Takes a base record and returns a transformed record. Use companion state for counters:

```kotlin
data class TransformedRecord(val feature: Double, val label: Int) {
  companion object {
    var accepted = 0
    fun make(record: SelfTestRecord): TransformedRecord? {
      if (record.count < 0) return null  // filter
      accepted++
      return TransformedRecord(feature = record.count * 2.0, label = record.count)
    }
  }
}
```

### Generator

Produces synthetic data with no base dataset. Return `null` to stop:

```kotlin
data class SyntheticRecord(val x: Float) {
  companion object {
    var counter = 0
    fun make(): SyntheticRecord? {
      if (counter >= 100) return null  // stop
      counter++
      return SyntheticRecord(x = kotlin.random.Random.nextFloat())
    }
  }
}
```

## Documentation

- [IFED README](https://github.com/JetBrains-Research/ifed/blob/main/README.md)
