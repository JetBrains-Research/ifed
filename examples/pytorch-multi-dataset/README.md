# Multi-Dataset

[IFED](../../README.md) / [Examples](../../docs/examples/README.md) / Multi-Dataset

Demonstrates using **multiple datasets** in a single federated task. The model
uses Iris features for classification and the `count` from the `Counts`
dataset as a per-sample loss weight.

## Setup

For editor support, run `uv sync` to create a user-managed `.venv`.

`ifed task run .` creates or reuses the task-local `.venv` for tool execution.
For local simulation, service files live under `~/.ifed/pytorch/env/sim/`.
Use `ifed task run . --server stgn` to run against staging.

Dependencies in `pyproject.toml` are checked against the target catalog when the task runs.

## What This Demonstrates

- **Multiple datasets**: `source()` receives one typed parameter per dataset
- **Merging in `source()`**: both datasets are combined into a single tensor dict
- **Dataset alignment**: records are matched by index across datasets
- **Inline data**: both datasets defined with `values` in `simulation.yaml`

## How Multi-Dataset Works

Define one `Dataset` subclass per source. The model declares one parameter per
dataset in its `source()` method and merges them into a single `Dict[str,
torch.Tensor]`. `forward()` and `loss()` then read columns from that dict:

```python
class Iris(Dataset):
  sepal_length = Float()
  sepal_width = Float()
  petal_length = Float()
  petal_width = Float()
  species = Integer()

class Counts(Dataset):
  count = Integer()

class MultiInputModel(FederatedModel):
  def source(self, iris: Iris, counts: Counts) -> Dict[str, torch.Tensor]:
    d = iris.tensors()
    d.update(counts.tensors())
    return d

  def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    x = torch.cat([
      data['sepal_length'].unsqueeze(1),
      data['sepal_width'].unsqueeze(1),
      data['petal_length'].unsqueeze(1),
      data['petal_width'].unsqueeze(1),
      data['count'].float().unsqueeze(1),
    ], dim=1)
    x = torch.relu(self.fc1(x))
    return self.fc2(x)

  def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    ce = torch.nn.functional.cross_entropy(output, data['species'].long(), reduction='none')
    weights = data['count'].float().clamp(min=1.0)
    weights = weights / weights.mean()
    return (ce * weights).mean()
```

Datasets are bound to `source()` parameters by type annotation. At training
time, records are aligned by index: the i-th Iris record is paired with the
i-th Counts record. If the datasets have different sizes, they are truncated to
the smallest. `iris.tensors()` returns a `{column: tensor}` dict, and
`d.update(counts.tensors())` merges the `count` column in.

In the `test()` function, pass one dict per agent to `play()`, keyed by dataset
class name, with each row as a plain dict:
```python
play(__file__, datasets=[
  {"Iris": iris_rows, "Counts": counts_rows},  # agent 1
  {"Iris": iris_rows, "Counts": counts_rows},  # agent 2
])
```

## Architecture

**Model** — A 2-layer classifier taking 4 Iris features plus the `count` field,
with Counts-weighted loss:
```
Input (4 Iris features + count) → Linear(5, 8) → ReLU → Linear(8, 3) → Output (3 classes)
```

The target label (`species`) comes from the Iris dataset. The Counts `count`
field is fed into `forward()` as a fifth input feature and reused in `loss()`
as a per-sample weight in the cross-entropy.

## Datasets

Two separate datasets, both using inline values:

**Iris** (6 records):
| Field | Type | Description |
|-------|------|-------------|
| `sepal_length` | float32 | Sepal length measurement |
| `sepal_width` | float32 | Sepal width measurement |
| `petal_length` | float32 | Petal length measurement |
| `petal_width` | float32 | Petal width measurement |
| `species` | int64 | Class label (0, 1, or 2) |

**Counts** (6 records):
| Field | Type | Description |
|-------|------|-------------|
| `count` | int32 | Per-sample loss weight |

Both are split across 2 agents (3 records each).

## Running

```bash
ifed task play .
ifed task run .
```

## See also

- [PyTorch model](../../docs/tasks/pytorch/model.md) — multiple `Dataset`-typed `source()` parameters.
- [Pitfalls](../../docs/tasks/pytorch/pitfalls.md#multi-dataset-batch-alignment) — alignment caveats.
- [pytorch-ppo-multi-ds](../pytorch-ppo-multi-ds/) — multi-dataset `source()` for RL.
