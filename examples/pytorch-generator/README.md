# Dataset Generator

[IFED](../../README.md) / [Examples](../../docs/examples/README.md) / Dataset Generator

Demonstrates **generator virtual datasets** — agents produce synthetic training
data on-the-fly without needing any physical dataset. This is useful when
training data can be algorithmically generated (e.g., synthetic augmentation,
mathematical functions, procedural data).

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

- **Generator virtual dataset**: `Synthetic.make(self)` produces records from scratch (no base dataset)
- **Stopping condition**: returning `None` from `make()` signals end of data
- **Counter/limit pattern**: state fields control how many records are generated
- **No physical dataset**: `simulation.yaml` has no `datasets` section — agents rely entirely on the generator
- **Binary classification** on random features

## How Generators Work

A generator is a `Dataset` subclass with a no-argument `make(self)` method.
At training time the IFED agent engine calls `make()` repeatedly until it
returns `None`:

```python
class Synthetic(Dataset):
  x = field(float, size=4)        # data field
  label = field(int)               # data field
  counter = state(int)             # builder state (persists across calls)

  def make(self) -> "Optional[Synthetic.Record]":
    if self.counter >= 50:
      return None                  # stop generating
    self.counter += 1
    x = torch.randn(4)
    label = torch.tensor(1 if x.sum().item() > 0 else 0)
    return Synthetic.Record(x=x, label=label)
```

Key rules:
- `make(self)` takes **no arguments** besides self (unlike transformers which take a base record)
- Return `None` to stop generation
- `state(dtype)` fields persist across calls and control generation
- `field(dtype)` fields are data schema — used by the model
- Use `DatasetName.Record(...)` to construct records
- The `IFED_GENERATOR_LIMIT` env var caps the maximum records (default: 10,000)

## Generators vs Transformers

| Aspect | Generator | Transformer |
|--------|-----------|-------------|
| `make()` signature | `make(self)` — no data argument | `make(self, r: Base.Record)` — takes a base record |
| Data source | Produces data from scratch | Transforms an existing dataset |
| Stopping | Returns `None` when done | Returns `None` to filter; stops when base is exhausted |
| Physical dataset | Not required | Required (the base dataset) |
| Use case | Synthetic data, augmentation | Feature engineering, filtering |

## Architecture

**Model** — A 2-layer binary classifier:
```
Input (4 random features) → Linear(4, 8) → ReLU → Linear(8, 2) → Output (2 classes)
```

The label is `1` if the sum of the 4 random features is positive, `0` otherwise.
This gives the model a learnable decision boundary.

## Configuration

| Parameter | Value | Why |
|-----------|-------|-----|
| `iterations` | 2 | Two federated rounds |
| `cardinality` | 2 | Two agents |
| Generator limit | 50 records per agent | Controlled by the `limit` state field |
| `batch_size` | 16 | Appropriate for 50 records |

## Running

```bash
ifed task test .
ifed task run .
```

## See also

- [Virtual datasets](../../docs/tasks/pytorch/virtual-datasets.md) — transformers and generators.
- [pytorch-transformer](../pytorch-transformer/) — transformer counterpart.
- [Pitfalls](../../docs/tasks/pytorch/pitfalls.md) — `state()` shadowing.
