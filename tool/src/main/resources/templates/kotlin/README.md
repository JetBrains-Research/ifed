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

- `federate()` finds datasets using mapping from `task.yaml`
- By default: `data` arg is mapped to `task.yaml/dataset` value
- For multiple datasets: use `task.yaml/datasets` with custom arg names

Example in `task.yaml`:
```yaml
datasets:
  - data1: federatedCompute/dataset1
  - data2: federatedCompute/dataset2
```

Then in `federate()`:
```kotlin
fun federate(state: AgentState, data1: Sequence<Record1>, data2: Sequence<Record2>)
```

## Documentation

- [IFED README](https://github.com/JetBrains-Research/ifed/blob/main/README.md)
