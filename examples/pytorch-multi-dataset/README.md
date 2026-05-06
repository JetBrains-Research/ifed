# Multi-Dataset

[IFED](../../README.md) / [Examples](../../docs/examples/README.md) / Multi-Dataset

Demonstrates using **multiple datasets** in a single federated task. The model
uses Iris features for classification and the `count` from the `Counts`
dataset as a per-sample loss weight.

## Setup

Run `ifed task init .` to install the IFED PyTorch environment from your default
server (prod). Use `ifed task init . --server stgn` to target staging instead.

The tool installs a server-defined set of allowed PyTorch packages into a shared
venv at `~/.ifed/pytorch/venv`. Your `<task>/.venv` is a symlink to it for IDE
auto-detection. Switching between prod and stgn re-initializes the shared venv.

`pyproject.toml` exists only for IDE auto-detection. Dependencies are managed
by the tool via the server's catalog — do not add a `[project.dependencies]`
section here.

## What This Demonstrates

- **Multiple datasets**: model `forward()` and `loss()` receive multiple `Dataset`-typed parameters
- **Signature-driven data binding**: model receives datasets as typed parameters in `forward()`/`loss()`
- **Dataset alignment**: records are matched by index across datasets
- **Inline data**: both datasets defined with `values` in `simulation.yaml`

## How Multi-Dataset Works

Define multiple `Dataset` subclasses and reference them as typed parameters in
the model's `forward()` and `loss()` methods:

```python
class Iris(Dataset):
  sepal_length = field(float)
  sepal_width = field(float)
  petal_length = field(float)
  petal_width = field(float)
  species = field(int)

class Counts(Dataset):
  count = field(int)

class MultiInputModel(nn.Module):
  def forward(self, iris: Iris, counts: Counts) -> torch.Tensor:
    x = torch.cat([
      iris.sepal_length.unsqueeze(1),
      iris.sepal_width.unsqueeze(1),
      iris.petal_length.unsqueeze(1),
      iris.petal_width.unsqueeze(1),
    ], dim=1)
    x = torch.relu(self.fc1(x))
    return self.fc2(x)

  def loss(self, output: torch.Tensor, iris: Iris, counts: Counts) -> torch.Tensor:
    ce = F.cross_entropy(output, iris.species.long(), reduction='none')
    weights = counts.count.float().clamp(min=1.0)
    weights = weights / weights.mean()
    return (ce * weights).mean()
```

Datasets are bound to model parameters by type annotations. At training time,
records are aligned by index: the i-th Iris record is paired with the i-th
Counts record. If the datasets have different sizes, they are truncated to the
smallest.

In the `test()` function, pass datasets as keyword arguments matching the
dataset class names:
```python
federate(MultiInputModel, agent_state, Iris=iris_data, Counts=counts_data)
```

## Architecture

**Model** — A 2-layer classifier taking 4 Iris features, with Counts-weighted loss:
```
Input (4 Iris features) → Linear(4, 8) → ReLU → Linear(8, 3) → Output (3 classes)
```

The target label (`species`) comes from the Iris dataset. The Counts `count`
field is used as a per-sample weight in the cross-entropy loss.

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
ifed task test .
ifed task run .
```

## See also

- [PyTorch model](../../docs/tasks/pytorch/model.md) — multiple `Dataset`-typed parameters.
- [Pitfalls](../../docs/tasks/pytorch/pitfalls.md#multi-dataset-batch-alignment) — alignment caveats.
- [pytorch-ppo-multi-ds](../pytorch-ppo-multi-ds/) — multi-dataset `preprocess()`.
