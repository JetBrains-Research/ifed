# PyTorch plans

[IFED](../../../README.md) / [Docs](../../README.md) / [Tasks](../README.md) / PyTorch

A PyTorch plan is `plan.py` containing exactly one `nn.Module` subclass plus server-side callbacks. Agent-side training runs in a C++ libtorch sandbox; server-side callbacks run in embedded CPython on the executor.

## Create

```bash
ifed task pytorch my_task
```

The scaffolded `my_task/` directory contains:

| File | Role |
|---|---|
| `plan.py` | One `nn.Module` subclass (with `forward`, `loss`, `federate()` config) plus optional server callbacks (`init`, `prepare`, `aggregate`, `finalize`) and `Dataset` subclasses. |
| `task.yaml` | Task config — iterations, agent population, dataset declarations, GPU requirements. |
| `simulation.yaml` | Per-agent dataset bindings used by `ifed task run` to feed simulated agents. |
| `pyproject.toml` | Python deps for `plan.py` — catalog packages plus any extras you add. See [dependencies](dependencies.md). |
| `type` | Engine marker — contains `PYTORCH`. Drives engine routing in the CLI. |

Walkthrough with sample data and assertions: [quickstart](../quickstart.md#pytorch-quickstart).

## Example

A minimal `plan.py` that classifies Iris flowers using federated SGD with FedAvg ([full source](../../../examples/pytorch-iris-classification/README.md)):

```python
import torch
import torch.nn as nn
from typing import Dict, NamedTuple

from ifed import Dataset, field, FederateConfig, Flow, Optimizer, EvalStage, load_params, dump_params

class AgentState(NamedTuple):
  params: Dict[str, torch.Tensor]
  metrics: Dict[str, float]

class AggrState(NamedTuple):
  params: Dict[str, torch.Tensor]
  metrics: Dict[str, float]

class ServerState(NamedTuple):
  model_params: Dict[str, torch.Tensor]
  round: int

class InterState(NamedTuple):
  round: int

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
    self.register_buffer("acc_sum", torch.zeros(1))
    self.register_buffer("n", torch.zeros(1))

  def load(self, state: AgentState) -> None:
    load_params(self, state.params)
    self.acc_sum.zero_()
    self.n.zero_()

  def dump(self) -> AgentState:
    accuracy = float((self.acc_sum / self.n.clamp_min(1.0)).item())
    return AgentState(
      params=dump_params(self),
      metrics={"accuracy": accuracy},
    )

  def forward(self, data: Iris) -> torch.Tensor:
    x = torch.cat([
      data.sepal_length.unsqueeze(1), data.sepal_width.unsqueeze(1),
      data.petal_length.unsqueeze(1), data.petal_width.unsqueeze(1),
    ], dim=1)
    return self.fc2(torch.relu(self.fc1(x)))

  def loss(self, output: torch.Tensor, data: Iris) -> torch.Tensor:
    return torch.nn.functional.cross_entropy(output, data.species.long())

  def evaluate(self, output: torch.Tensor, data: Iris, stage: EvalStage) -> None:
    pred = output.argmax(dim=-1)
    self.acc_sum += (pred == data.species.long()).sum().float()
    self.n += float(data.species.numel())

  @staticmethod
  def federate() -> FederateConfig:
    return FederateConfig(
      flow=Flow.Train(
        optimizer=Optimizer.Sgd(lr=0.01),
        evaluate=Flow.Train.Evaluate(
          stage=EvalStage.AFTER_TRAIN,
          dataset_frac=0.2,
        ),
      ),
      batch_size=32,
    )

def init(model: IrisClassifier) -> ServerState:
  return ServerState(model_params=model.state_dict(), round=0)

def prepare(server_state: ServerState):
  return (
    AgentState(params=server_state.model_params, metrics={}),
    InterState(round=server_state.round),
  )

def aggregate(agent_states: list[AgentState]) -> AggrState:
  return AggrState(
    params={
      key: torch.stack([s.params[key] for s in agent_states]).mean(dim=0)
      for key in agent_states[0].params
    },
    metrics={},
  )

def finalize(aggr_state: AggrState, inter_state: InterState) -> ServerState:
  return ServerState(
    model_params=aggr_state.params,
    round=inter_state.round + 1,
  )
```

The model declares its dataset via the `data: Iris` type annotation — IFED auto-wires fields by name. `loss()` receives the same dataset (so `data.species` is the label). `evaluate()` accumulates accuracy on a 20% held-out test split using `register_buffer` accumulators that are zeroed in `load()` and packed into metrics in `dump()`. `federate()` returns the per-iteration training config. The server-side callbacks (`init` → `prepare` → `aggregate` → `finalize`) form the FedAvg loop: ship weights to agents, average the trained weights, fold them back into the next `ServerState`.

## Reading order

1. [Model](model.md) — the `nn.Module`, signature-driven binding, `loss()` method, TorchScript constraints.
2. [Datasets](datasets.md) — `Dataset` subclasses, `field()`, `Iris.Record` NamedTuple.
3. [Virtual datasets](virtual-datasets.md) — transformers and generators with `make()`.
4. [Federate config](federate-config.md) — optimizers, batch size, local epochs.
5. [Server callbacks](server-callbacks.md) — `init`, `prepare`, `aggregate`, `finalize`.
6. [GPU support](gpu.md) — `require.gpu`, CUDA, MPS.
7. [External weights](external-weights.md) — `torch.load(...)` in `__init__` baking pretrained / frozen weights into the scripted artifact.
8. [RL recipes](rl-recipes.md) — PPO, DPO, DRPO, KTO with `preprocess()` and a typed context dataclass.
9. [Pitfalls](pitfalls.md) — TorchScript flat layers, name shadowing, batch alignment.

## Training features

PyTorch-specific knobs in `FederateConfig`:

- [Evaluation](../../features/evaluation.md) — hold out a test split and compute metrics (accuracy, loss, etc.) at configurable stages.
- [Optimizers](../../features/optimizers.md) — `Optimizer.Sgd` for local training; server-side adaptive optimization.
- [Multi-epoch local training](../../features/multi-epoch.md) — `local_epochs=N` to trade communication for compute.
- [Reinforcement learning](../../features/reinforcement-learning.md) — PPO, DPO, DRPO, KTO with `preprocess()` and auto-detected frozen reference policies.

## See also

- [Concepts](../../concepts.md) — federated lifecycle.
- [Examples](../../examples/README.md) — runnable PyTorch plans.
- [Troubleshooting](../troubleshooting.md) — error categories and remediation.
