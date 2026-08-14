# Dataset Generator

[IFED](../../README.md) / [Examples](../../docs/examples/README.md) / Dataset Generator

Demonstrates **deriving training data in `source()`** — agents take raw input
columns and compute the features and labels the model needs, without storing a
pre-labeled dataset. This is useful when labels follow a known rule, or when
training data is synthetic (e.g. mathematical functions, procedural data).

## Setup

For editor support, run `uv sync` to create a user-managed `.venv`.

`ifed task run .` creates or reuses the task-local `.venv` for tool execution.
For local simulation, service files live under `~/.ifed/pytorch/env/sim/`.
Use `ifed task run . --server stgn` to run against staging.

Dependencies in `pyproject.toml` are checked against the target catalog when the task runs.

## What This Demonstrates

- **Label derivation in `source()`**: the model reads a raw `Noise` column and computes the label from it
- **Synthetic input**: play mode feeds random noise to each agent — no pre-labeled dataset is needed
- **Per-agent data**: `play(datasets=[...])` passes one dataset dict per agent
- **Binary classification** on random features

## How `source()` Builds the Training Set

The dataset declares only the raw input the agent holds — here, a 4-element
vector `x`:

```python
class Noise(Dataset):
  x = Float(4)
```

The model's `source(self, ds)` method turns that raw input into the tensors the
model trains on. It reads the column with `.tensor()`, derives the label, and
returns a dict keyed by the names `forward()` and `loss()` expect:

```python
def source(self, ds: Noise) -> Dict[str, torch.Tensor]:
  x = ds.x.tensor()
  label = (x.sum(dim=1) > 0).long()
  return {"x": x, "label": label}
```

The label is `1` if the sum of the 4 features is positive, `0` otherwise. This
gives the model a learnable decision boundary, computed on the fly rather than
stored.

Key points:
- `source()` runs once per round, per agent, before training.
- Field access returns a column object — call `.tensor()` to get the tensor.
- The returned dict keys (`"x"`, `"label"`) are how `forward()` and `loss()` read the data.
- Any feature engineering, filtering, or synthesis happens here — there is no separate transform step.

## The Model

`BinaryClassifier` subclasses `FederatedModel` and passes its training config to
`super().__init__()`:

```python
class BinaryClassifier(FederatedModel):
  def __init__(self):
    super().__init__(
      flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01), local_epochs=1),
      batch_size=16,
    )
    self.fc1 = nn.Linear(4, 8)
    self.fc2 = nn.Linear(8, 2)

  def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    x = torch.relu(self.fc1(data['x']))
    return self.fc2(x)

  def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    return torch.nn.functional.cross_entropy(output, data['label'].long())
```

`forward()` and `loss()` take the dict produced by `source()` and read fields by
key. The network is a 2-layer classifier:

```
Input (4 features) → Linear(4, 8) → ReLU → Linear(8, 2) → Output (2 classes)
```

## Local Testing

The `__main__` block synthesizes the raw input and runs the plan locally with `play()`. It
passes one dataset dict per agent — each dict maps the dataset class name to a
list of row dicts:

```python
if __name__ == "__main__":
  from ifed.player import play

  def make_noise(n=50):
    return [{"x": torch.randn(4)} for _ in range(n)]

  play(__file__, datasets=[
    {"Noise": make_noise()},
    {"Noise": make_noise()},
  ])
```

Each agent receives 50 random rows; `source()` derives the labels.

## Configuration

| Parameter | Value | Why |
|-----------|-------|-----|
| `iterations` | 2 | Two federated rounds |
| `cardinality` | 2 | Two agents |
| `batch_size` | 16 | Set in `super().__init__()` |
| Rows per agent | 50 | Set by `make_noise()` in the `__main__` block |

`simulation.yaml` declares two agent instances and no `datasets` section — the
raw input comes from the `__main__` block, and the labels are derived in `source()`.

## Running

```bash
ifed task play .
ifed task run . --server simulation
```

## See also

- [Datasets](../../docs/tasks/pytorch/datasets.md) — declaring fields and reading them in `source()`.
- [Model](../../docs/tasks/pytorch/model.md) — `FederatedModel`, `forward()`, and `loss()`.
- [pytorch-transformer](../pytorch-transformer/) — deriving features from a richer dataset.
