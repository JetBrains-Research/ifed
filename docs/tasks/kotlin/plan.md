# Plan

[IFED](../../../README.md) / [Docs](../../README.md) / [Tasks](../README.md) / [Kotlin](README.md) / Plan

A Kotlin plan defines the federated computation as a set of pure top-level functions operating on typed data classes. There is no framework — the runtime invokes these functions by name, with arguments matching by type.

## Function signatures

| Function    | Signature                                            | Description                                                                |
|-------------|------------------------------------------------------|----------------------------------------------------------------------------|
| `init`      | `() -> ServerState`                                  | Initial state. Skipped if `--in` or `init:` in `task.yaml` provides one.   |
| `prepare`   | `(ServerState) -> Pair<AgentState, InterState>`      | Split server state into per-agent state and intermediate state.            |
| `federate`  | `(AgentState, Sequence<DataRecord>) -> AgentState`   | Local agent computation; returns updated agent state.                      |
| `aggregate` | `(Sequence<AgentState>) -> AggrState`                | Combine all agent results.                                                 |
| `finalize`  | `(AggrState, InterState) -> ServerState`             | Merge into next iteration's server state.                                  |

Optional:

| Function | Signature      | Description                                       |
|----------|----------------|---------------------------------------------------|
| `test`   | `() -> Unit`   | Smoke test executed by `ifed task test <task>`.   |

## State types

Define data classes for each stage. Class names can be arbitrary — `Foo`, `Round1State`, anything — as long as the function signatures use them consistently. You can reuse the same class for multiple stages.

```kotlin
data class ServerState(val weights: List<Double>, val round: Int)
data class AgentState(val gradients: List<Double>)
data class InterState(val learningRate: Double)
data class AggrState(val avgGradients: List<Double>)
```

## Full example

From [`examples/kotlin-counter/`](../../../examples/kotlin-counter/README.md):

```kotlin
data class ServerState(val totalCount: Int)
data class AgentState(val localCount: Int)
data class InterState(val interCount: Int)
data class AggrState(val aggCount: Int)
data class SelfTestRecord(val count: Int)

fun init() = ServerState(0)

fun prepare(serverState: ServerState) =
  AgentState(serverState.totalCount / 2) to InterState(serverState.totalCount)

fun federate(state: AgentState, data: Sequence<SelfTestRecord>) =
  AgentState(state.localCount + data.sumOf { it.count })

fun aggregate(agentStates: Sequence<AgentState>) =
  AggrState(agentStates.sumOf { it.localCount })

fun finalize(aggrState: AggrState, interState: InterState) =
  ServerState(aggrState.aggCount + interState.interCount)

fun test() {
  val s = init()
  val (a, i) = prepare(s)
  val a1 = federate(a, sequenceOf(SelfTestRecord(1), SelfTestRecord(2)))
  val a2 = federate(a, sequenceOf(SelfTestRecord(10), SelfTestRecord(20)))
  val agg = aggregate(sequenceOf(a1, a2))
  val result = finalize(agg, i)
  println("Result: $result")
}
```

## Multiple datasets in `federate`

`federate()` accepts multiple `Sequence<XxxRecord>` parameters, one per dataset. The dataset name is inferred from each record class:

```kotlin
fun federate(
  state: AgentState,
  iris: Sequence<IrisRecord>,
  selfTest: Sequence<SelfTestRecord>,
): AgentState { ... }
```

See [`examples/kotlin-multi-dataset/`](../../../examples/kotlin-multi-dataset/README.md).

## Tracing during simulation

To see runtime values during `ifed task run`, prefix prints with `#`:

```kotlin
println("#round=$round, sum=$sum")
```

Lines starting with `#` are surfaced as trace output.

## Directory structure

```text
my_kotlin_task/
├── task.yaml
├── simulation.yaml
├── src/main/kotlin/Plan.kt
├── build.gradle.kts
├── settings.gradle.kts
├── type                         # contains "KOTLIN"
└── runs/<run-id>/
    ├── plan.jar                 # compiled plan
    └── <task-id>.state          # result state
```

## See also

- [Datasets](datasets.md) — `<Name>Record` naming convention.
- [Virtual datasets](virtual-datasets.md) — `companion object { fun make() }`.
- [Pitfalls](pitfalls.md) — PascalCase, state lifetime.
- [task.yaml](../task-yaml.md) — declare `datasets:`, `iterations`, etc.
- Example: [`examples/kotlin-counter/`](../../../examples/kotlin-counter/README.md).
