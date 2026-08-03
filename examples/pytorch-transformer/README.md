# Dataset Transformer

[IFED](../../README.md) / [Examples](../../docs/examples/README.md) / Dataset Transformer

Demonstrates **whole-tensor transforms in `source()`** — filtering raw Iris
records and deriving a stacked feature tensor that `forward()` and `loss()`
consume.

## Setup

For editor support, run `uv sync` to create a user-managed `.venv`.

`ifed task run .` creates or reuses the task-local `.venv` for tool execution.
For local simulation, service files live under `~/.ifed/pytorch/env/sim/`.
Use `ifed task run . --server stgn` to run against staging.

Dependencies in `pyproject.toml` are checked against the target catalog when the task runs.

## What This Demonstrates

- **`source()` transform**: the model's `source()` method turns a raw `Iris`
  dataset into the tensors the model trains on
- **Record filtering**: a boolean mask (`sepal_length >= 4.5`) drops rows before training
- **Feature stacking**: four scalar columns become one `[N, 4]` feature tensor
- **Typed columns**: `Float()` and `Integer()` declare the dataset schema; column
  access uses `.tensor()` to get the underlying tensor

## How `source()` Works

`source(self, data: Iris)` runs once per round on each agent's local data. It
receives the typed `Iris` dataset, and returns a `Dict[str, torch.Tensor]` whose
keys `forward()` and `loss()` read by name:

```python
def source(self, data: Iris) -> Dict[str, torch.Tensor]:
  sepal_length = data.sepal_length.tensor()
  keep = sepal_length >= 4.5
  features = torch.stack([
    sepal_length,
    data.sepal_width.tensor(),
    data.petal_length.tensor(),
    data.petal_width.tensor(),
  ], dim=1)
  return {
    "features": features[keep],
    "label": data.species.tensor()[keep],
  }
```

Key rules:
- Column access (`data.sepal_length`) returns a column object; call `.tensor()`
  to get the 1-D tensor
- Filter by building a boolean mask and indexing the tensors with it
- The returned dict keys (`"features"`, `"label"`) are how `forward()` and
  `loss()` reach the data

## Architecture

**Model** — A 2-layer MLP operating on the 4-element stacked feature tensor:

```
Input (features: [4]) → Linear(4, 16) → ReLU → Linear(16, 3) → Output (3 classes)
```

`forward()` and `loss()` read the tensors `source()` produced:

```python
def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
  x = torch.relu(self.fc1(data['features']))
  return self.fc2(x)

def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
  return torch.nn.functional.cross_entropy(output, data['label'].long())
```

Training hyperparameters are set in `__init__` via `super().__init__(flow=..., batch_size=...)`:

```python
super().__init__(
  flow=Flow.Train(
    optimizer=Optimizer.Sgd(lr=0.01, momentum=0.9),
    local_epochs=1,
  ),
  batch_size=32,
)
```

## Dataset

Raw Iris data is filtered at training time inside `source()`:

| Stage        | Records       | Description                              |
|--------------|---------------|------------------------------------------|
| Raw Iris     | ~150          | All Iris records from the parquet file   |
| After filter | ~130          | Rows with `sepal_length >= 4.5`          |
| Split        | ~65 per agent | Filtered rows partitioned across 2 agents |

## Running

```bash
ifed task play .
ifed task run . --server simulation
```

## See also

- [PyTorch datasets](../../docs/tasks/pytorch/datasets.md) — schema columns and `source()`.
- [PyTorch model](../../docs/tasks/pytorch/model.md) — `FederatedModel`, `forward()`, `loss()`.
