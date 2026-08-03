# Kotlin plans

[IFED](../../../README.md) / [Docs](../../README.md) / [Tasks](../README.md) / Kotlin

A Kotlin plan is `Plan.kt` containing pure top-level functions on data classes. The Kotlin engine is suited for arbitrary federated computation — counting, aggregation, statistical estimation — that doesn't need a neural network. There is no training loop.

## Create

```bash
ifed task kotlin my_task
```

The scaffolded `my_task/` directory contains:

| File | Role |
|---|---|
| `src/main/kotlin/Plan.kt` | Top-level functions — `init`, `prepare`, `federate`, `aggregate`, `finalize` — plus the data classes for state and `<Name>Record` types. |
| `task.yaml` | Task config — iterations, agent population, dataset declarations. |
| `simulation.yaml` | Per-agent dataset bindings used by `ifed task run --server simulation` to feed simulated agents. |
| `build.gradle.kts`, `settings.gradle.kts` | Gradle scripts for compiling the plan jar (used by the IFED Kotlin engine via reflection). |
| `type` | Engine marker — contains `KOTLIN`. Drives engine routing in the CLI. |

Walkthrough with sample data and assertions: [quickstart](../quickstart.md#kotlin-quickstart).

## Example

A minimal `Plan.kt` that sums a counter across agents ([full source](../../../examples/kotlin-counter/README.md)):

```kotlin
data class ServerState(val totalCount: Int)
data class AgentState(val runningTotal: Int)
data class InterState(val previousTotal: Int)
data class AggrState(val sumOfAgents: Int)
data class CountsRecord(val count: Int)

fun init(): ServerState =
  ServerState(totalCount = 0)

fun prepare(serverState: ServerState): Pair<AgentState, InterState> =
  AgentState(runningTotal = 0) to InterState(previousTotal = serverState.totalCount)

fun federate(state: AgentState, counts: Sequence<CountsRecord>): AgentState {
  val localSum = counts.sumOf { it.count }
  return AgentState(runningTotal = state.runningTotal + localSum)
}

fun aggregate(agentStates: Sequence<AgentState>): AggrState =
  AggrState(sumOfAgents = agentStates.sumOf { it.runningTotal })

fun finalize(aggrState: AggrState, interState: InterState): ServerState =
  ServerState(totalCount = interState.previousTotal + aggrState.sumOfAgents)
```

Top-level functions plus `data class` state — no framework, no DI. The `Sequence<CountsRecord>` parameter binds to a dataset named `Counts` (record class name with the `Record` suffix stripped).

## Reading order

1. [Plan](plan.md) — function signatures, state types, the `init`/`prepare`/`federate`/`aggregate`/`finalize` flow.
2. [Datasets](datasets.md) — `<Name>Record` convention, dataset-name inference.
3. [Virtual datasets](virtual-datasets.md) — `companion object { fun make() }` transformers and generators.
4. [Pitfalls](pitfalls.md) — PascalCase, companion-object state lifetime, version pinning.

## See also

- [Concepts](../../concepts.md) — federated lifecycle.
- [Examples](../../examples/README.md) — runnable Kotlin plans.
- [Agent SDK](../../dev/agent-sdk.md) — `@Dataset` annotation for pushing typed data from JVM agents.
