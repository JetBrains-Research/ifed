# PyTorch federated task

A federated learning task using the IFED PyTorch engine. Agent-side training runs in a libtorch C++ sandbox; server-side callbacks run in embedded CPython.

## File structure

| File              | Purpose                                                 |
|-------------------|---------------------------------------------------------|
| `plan.py`         | Model class + server callbacks.                         |
| `task.yaml`       | Task config: population, iterations, datasets, GPU.     |
| `simulation.yaml` | Simulation agents config.                               |
| `pyproject.toml`  | Python deps (for IDE support; runtime uses sandbox libtorch). |
| `Makefile`        | `make test` / `make simulate` / `make stgn` / `make prod`. |

## Setup

Run `ifed task sync .` to reconcile `pyproject.toml` and the task venv with the
server catalog (defaults to prod). Use `ifed task sync . --server stgn` to target
staging instead.

The tool maintains a per-server cache venv at `~/.ifed/pytorch/cache/<alias>/`
with the catalog packages. Each task gets its own `.venv` (created with
`--system-site-packages` inheriting from the cache) so extra deps from
`pyproject.toml` are isolated per task.

## Quick start

```bash
make test       # eager-mode smoke test of plan.py's test()
make simulate   # full local simulation with synthetic agents
make stgn       # run against staging
make prod       # run against production
```

Equivalent CLI commands:

```bash
ifed task test .
ifed task run .
ifed task run . --server URL
```

## Plan structure (recap)

```python
from ifed import Dataset, field, FederateConfig, Flow, Optimizer

class Iris(Dataset):
  sepal_length = field(float)
  species = field(int)
  # ...

class IrisClassifier(nn.Module):
  def forward(self, data: Iris) -> torch.Tensor: ...
  def loss(self, output, data: Iris) -> torch.Tensor: ...
  @staticmethod
  def federate() -> FederateConfig:
    return FederateConfig(
      flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01)),
    )
```

The model declares its data inputs by **type annotation** — `data: Iris` — and the compiler wires it. There is no `inputs=[...]` list, no top-level `federate_config()`, no `Loss.CrossEntropy()` — define `loss()` as a method instead.

## Documentation

For the full PyTorch engine guide — model class, datasets, virtual datasets, GPU support, RL recipes, pitfalls — see `docs/tasks/pytorch/` in the IFED repository:

https://github.com/JetBrains-Research/ifed/tree/main/docs/tasks/pytorch
