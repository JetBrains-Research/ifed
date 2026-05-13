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
| `pyproject.toml` | Python deps for `plan.py` (the agent-side `ifed` stub plus user-pinned libraries). |
| `type` | Engine marker — contains `PYTORCH`. Drives engine routing in the CLI. |

Walkthrough with sample data and assertions: [quickstart](../quickstart.md#pytorch-quickstart).

## Example

A minimal `plan.py` that classifies Iris flowers using federated SGD with FedAvg ([full source](../../../examples/pytorch-iris-classification/README.md)):

```python
import torch
import torch.nn as nn
from dataclasses import dataclass, field as dc_field
from typing import NewType

from ifed import Dataset, field, FederateConfig, Flow, Optimizer

AgentState = NewType("AgentState", dict[str, torch.Tensor])
AggrState = NewType("AggrState", dict[str, torch.Tensor])

@dataclass
class ServerState:
  model_params: dict[str, torch.Tensor] = dc_field(default_factory=dict)
  round: int = 0

@dataclass
class InterState:
  round: int = 0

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

def init(model: IrisClassifier) -> ServerState:
  return ServerState(model_params=model.state_dict(), round=0)

def prepare(server_state: ServerState):
  return dict(server_state.model_params), InterState(round=server_state.round)

def aggregate(agent_states: list[AgentState]) -> AggrState:
  return AggrState({
    key: torch.stack([s[key] for s in agent_states]).mean(dim=0)
    for key in agent_states[0]
  })

def finalize(aggr_state: AggrState, inter_state: InterState) -> ServerState:
  return ServerState(model_params=dict(aggr_state), round=inter_state.round + 1)
```

The model declares its dataset via the `data: Iris` type annotation — IFED auto-wires fields by name. `loss()` receives the same dataset (so `data.species` is the label). `federate()` returns the per-iteration training config. The server-side callbacks (`init` → `prepare` → `aggregate` → `finalize`) form the FedAvg loop: ship weights to agents, average the trained weights, fold them back into the next `ServerState`.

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

- [Optimizers](../../features/optimizers.md) — `Optimizer.Sgd` / `Adam` / `AdamW`.
- [Multi-epoch local training](../../features/multi-epoch.md) — `local_epochs=N` to trade communication for compute.
- [Reinforcement learning](../../features/reinforcement-learning.md) — PPO, DPO, DRPO, KTO with `preprocess()` and auto-detected frozen reference policies.

## See also

- [Concepts](../../concepts.md) — federated lifecycle.
- [Examples](../../examples/README.md) — runnable PyTorch plans.
- [Troubleshooting](../troubleshooting.md) — error categories and remediation.
