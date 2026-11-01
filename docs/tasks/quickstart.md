# Quickstart

[IFED](../../README.md) / [Docs](../README.md) / [Tasks](README.md) / Quickstart

Choose [PyTorch](pytorch/quickstart.md) to train a model from Python, or follow the [Kotlin walkthrough](#kotlin-quickstart) below for a computation on typed records. Both start locally.

## Install

```bash
curl -fsSL https://raw.githubusercontent.com/JetBrains-Research/ifed/main/tool/install.sh | sh
```

While the repository is private, use the [authenticated install steps](../cli/upgrade.md#install). To select `stgn` or pin a version, see [upgrade](../cli/upgrade.md).

## PyTorch quickstart

Follow [Train your first model](pytorch/quickstart.md) to create a Python task, run it on local sample data, and save its weights.

## Kotlin quickstart

The Kotlin engine is for arbitrary federated computation on typed records — not neural networks. The "hello world" is a distributed counter.

### Scaffold

```bash
ifed task kotlin my_task
```

This creates a `my_task/` directory with `src/main/kotlin/Plan.kt`, `task.yaml`, `simulation.yaml`, `build.gradle.kts`, `settings.gradle.kts`, and a `type` marker.

### Plan structure

`Plan.kt` is pure top-level functions on data classes — no framework, no DI:

```kotlin
data class ServerState(val totalCount: Int)
data class AgentState(val localCount: Int)
data class InterState(val previousTotal: Int)
data class AggrState(val sum: Int)
data class CountsRecord(val count: Int)

fun init() = ServerState(0)

fun prepare(s: ServerState) =
  AgentState(0) to InterState(s.totalCount)

fun federate(state: AgentState, data: Sequence<CountsRecord>) =
  AgentState(state.localCount + data.sumOf { it.count })

fun aggregate(states: Sequence<AgentState>) =
  AggrState(states.sumOf { it.localCount })

fun finalize(agg: AggrState, inter: InterState) =
  ServerState(agg.sum + inter.previousTotal)

fun test() {
  val s = init()
  val (a, i) = prepare(s)
  val a1 = federate(a, sequenceOf(CountsRecord(1), CountsRecord(2)))
  val a2 = federate(a, sequenceOf(CountsRecord(10)))
  val agg = aggregate(sequenceOf(a1, a2))
  println(finalize(agg, i))
}
```

Record class names follow the `<Name>Record` convention; the dataset name is the prefix (`CountsRecord` → `Counts`).

### Smoke test

```bash
ifed task play my_task     # compiles Plan.kt and runs test()
```

### Run in simulation

```bash
ifed task run my_task --server simulation
```

### Next steps

- [Kotlin plan](kotlin/plan.md) — function signatures and state types.
- [Datasets](kotlin/datasets.md) — record classes and `<Name>Record` convention.
- [Pitfalls](kotlin/pitfalls.md) — naming rules and version pinning.
- Hello-world example: [`examples/kotlin-counter/`](../../examples/kotlin-counter/README.md).

## See also

- [Concepts](../concepts.md) — what's happening under the hood.
- [Examples catalog](../examples/README.md) — plans organized by feature.
- [CLI reference](../cli/README.md) — every flag.
