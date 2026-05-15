# Quickstart

[IFED](../../README.md) / [Docs](../README.md) / [Tasks](README.md) / Quickstart

Five-minute tour: install the CLI, scaffold a task, run it in simulation. Two parallel paths follow — pick the one that matches your engine.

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

This creates a `my_task/` directory with `plan.py`, `task.yaml`, `simulation.yaml`, `pyproject.toml` (declaring Python dependencies — see [dependencies](pytorch/dependencies.md)), and a `type` marker.

### Plan structure

`plan.py` defines:

```python
from ifed import Dataset, field, FederateConfig, Flow, Optimizer

class Iris(Dataset):
  sepal_length = field(float)
  sepal_width = field(float)
  petal_length = field(float)
  petal_width = field(float)
  species = field(int)

class IrisClassifier(nn.Module):
  def __init__(self):
    super().__init__()
    self.fc1 = nn.Linear(4, 16)
    self.fc2 = nn.Linear(16, 3)

  def forward(self, data: Iris) -> torch.Tensor:
    x = torch.cat([
      data.sepal_length.unsqueeze(1), data.sepal_width.unsqueeze(1),
      data.petal_length.unsqueeze(1), data.petal_width.unsqueeze(1),
    ], dim=1)
    return self.fc2(torch.relu(self.fc1(x)))

  def loss(self, output: torch.Tensor, data: Iris) -> torch.Tensor:
    return torch.nn.functional.cross_entropy(output, data.species.long())

  @staticmethod
  def federate() -> FederateConfig:
    return FederateConfig(
      flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01, momentum=0.9)),
    )
```

Plus the four server callbacks `init`, `prepare`, `aggregate`, `finalize` (see [PyTorch server callbacks](pytorch/server-callbacks.md)).

The model receives the dataset by typed parameter — `data: Iris` — and the compiler wires that automatically. No `inputs=[...]` lists.

### Smoke test (no infrastructure)

```bash
ifed task test my_task     # runs plan.py's test() in eager mode
```

### Run in simulation

```bash
ifed task run my_task      # spins up local Temporal + agents
```

### Next steps

- [PyTorch model](pytorch/model.md) — TorchScript constraints, signature-driven binding, loss method.
- [Datasets](pytorch/datasets.md) — `Dataset` subclasses with `field()` and `state()`.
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
ifed task test my_task     # compiles Plan.kt and runs test()
```

### Run in simulation

```bash
ifed task run my_task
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
