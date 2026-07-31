# PyTorch federated task

A federated learning task using the IFED PyTorch engine. Agent-side training runs in a libtorch C++ sandbox; server-side callbacks run in embedded CPython.

## File structure

| File              | Purpose                                                 |
|-------------------|---------------------------------------------------------|
| `plan.py`         | Model class + server callbacks.                         |
| `task.yaml`       | Task config: population, iterations, datasets, GPU.     |
| `simulation.yaml` | Simulation agents config.                               |
| `pyproject.toml`  | Python deps (for IDE support; runtime uses sandbox libtorch). |
| `Makefile`        | `make play` / `make simulate` / `make stgn` / `make prod`. |

## Setup

Run `uv sync` when you want to create the task-local `.venv` for editing or IDE support.
`ifed task run` creates or reuses that `.venv` before compiling the plan.
Local simulator service files live under `~/.ifed/pytorch/env/sim/`.

## Quick start

```bash
make play       # eager-mode smoke test of plan.py's test()
make simulate   # full local simulation with synthetic agents
make stgn       # run against staging
make prod       # run against production
```

Equivalent CLI commands:

```bash
ifed task play .
ifed task run . --server simulation
ifed task run .                      # production (the default)
ifed task run . --server stgn
```

## Plan structure (recap)

```python
from ifed import Dataset, Float, Integer, FederatedModel, Flow, Optimizer, load_params, dump_params

class Iris(Dataset):
  sepal_length = Float()
  species = Integer()
  # ...

class IrisClassifier(FederatedModel):
  def __init__(self):
    super().__init__(flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01)), batch_size=32)
    # ... layers ...

  def source(self, iris: Iris) -> Dict[str, torch.Tensor]:
    return {"features": ..., "label": iris.species.tensor()}

  def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor: ...
  def loss(self, output, data: Dict[str, torch.Tensor]) -> torch.Tensor: ...
  def load(self, state): load_params(self, state.params)
  def dump(self): return AgentState(params=dump_params(self), metrics={})
```

The model subclasses `FederatedModel` and declares its training config in `__init__`. `source()` turns the raw dataset into the `Dict[str, Tensor]` the model trains on — `forward()`/`loss()` consume that dict. The loss is a method you define, not a config field.

## Documentation

For the full PyTorch engine guide — model class, datasets, data transformation in `source()`, metrics, GPU support, RL recipes, pitfalls — see `docs/tasks/pytorch/` in the IFED repository:

https://github.com/JetBrains-Research/ifed/tree/main/docs/tasks/pytorch
