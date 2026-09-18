# Quickstart

[IFED](../../README.md) / [Docs](../README.md) / [Tasks](README.md) / Quickstart

Install the CLI, scaffold a task, run it in simulation. Two parallel paths follow — pick the one that matches your engine.

The PyTorch scaffold runs locally by default using Python. Kotlin tasks use `ifed task run`, which targets production unless passed `--server simulation`.

## Install

```bash
curl -fsSL https://packages.jetbrains.team/files/p/fed/fedor/ifed/tool/stable/install.sh | sh
```

Other channels: see [upgrade](../cli/upgrade.md).

## PyTorch quickstart

The "hello world" PyTorch task is an Iris classifier: 4 features → 3 species, trained federated with FedAvg (Federated Averaging — see [glossary](../glossary.md)) over a few iterations.

### Scaffold

```bash
ifed task pytorch my_task
```

This creates `plan.py`, `pyproject.toml`, a `Makefile`, and a `type` marker.
The script defines an Iris dataset and uses `ifed.build_train()` with an ordinary
`nn.Sequential` network. Task settings live in Python.

### Run locally

```bash
cd my_task
uv run python plan.py
```

The default uses two local agents with synthetic data through `LocalDatastore`.
The script prints training metrics and saves weights to `model.pt`.

### Run on federated agents

```bash
uv run python plan.py --server stgn --iterations 5
```

The script switches to `FederatedDatastore` and calls the same `ifed.submit()` API.
Use `--server prod` for production, or pass a server URL. `make play`, `make stgn`
and `make prod` provide shortcuts. Use `--help` for all task settings, including
agent requirements, dataset policies and metrics reporting. PyTorch tasks execute directly in Python;
`ifed task run` is for Kotlin.

### Next steps

- [PyTorch model](pytorch/model.md) — `FederatedModel`, `source()`, TorchScript constraints, loss method.
- [Datasets](pytorch/datasets.md) — `Dataset` subclasses with column descriptors and the `source()` column API.
- [Federate config](pytorch/federate-config.md) — optimizers, batch size, epochs.
- Hello-world example: [`examples/pytorch-iris-classification/`](../../examples/pytorch-iris-classification/README.md).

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
