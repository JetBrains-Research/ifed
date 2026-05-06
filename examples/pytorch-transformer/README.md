# Dataset Transformer

[IFED](../../README.md) / [Examples](../../docs/examples/README.md) / Dataset Transformer

Demonstrates **virtual dataset transformers** — a builder that transforms raw
Iris records into a derived dataset at training time, with record filtering and
persistent state across builder calls.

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

- **Virtual dataset transformer**: `Features.make(self, r: Iris.Record)` builds a new dataset from an existing one
- **Record filtering**: returning `None` from `make()` excludes the record
- **State persistence**: the `accepted` counter persists across `make()` calls, tracking how many records pass the filter
- **Sized field**: `field(float, size=4)` declares a 4-element tensor input
- **State descriptor**: `state(int)` for builder state that persists across `make()` calls
- **Automatic builder compilation**: `make()` is compiled to TorchScript via `torch.jit.script`

## How Transformers Work

A transformer is a `Dataset` subclass with a `make(self, r: Base.Record)` method.
At training time, the IFED agent engine iterates over the base dataset (Iris)
and calls `make()` for each record to produce the derived dataset (Features):

```python
class Features(Dataset):
  features = field(float, size=4)     # data field
  label = field(int)                   # data field
  accepted = state(int)                # builder state (not a data field)

  def make(self, r: "Iris.Record") -> "Optional[Features.Record]":
    if r.sepal_length.item() < 4.5:    # filter small sepals
      return None
    self.accepted += 1                  # count accepted records
    return Features.Record(
      features=torch.stack([r.sepal_length, r.sepal_width,
                            r.petal_length, r.petal_width]),
      label=r.species,
    )
```

Key rules:
- `field(dtype)` declares **data fields** — used by the model's `forward()`/`loss()`
- `state(dtype)` declares **builder state** — persists across `make()` calls, not part of schema
- Use `self.xxx` to access state, `DatasetName.Record(...)` to construct records
- Return `None` to filter out a record
- Return `Optional[Features.Record]` type hint is required

## Under the Hood

The IFED build system compiles `make()` into TorchScript:
1. A `NamedTuple` is generated from the Dataset fields
2. `Dataset.Record(...)` is rewritten to `Dataset(...)` (NamedTuple constructor)
3. The method is wrapped in a `Builder(nn.Module)` with state as module attributes
4. `torch.jit.script(Builder())` produces a `.pt` file
5. The C++ bridge calls the builder record-by-record, checking `isNone()` for filtering

## Architecture

**Model** — Same 2-layer MLP as the Iris example, but operating on the
4-element stacked feature tensor instead of 4 separate scalar inputs:
```
Input (features: [4]) → Linear(4, 16) → ReLU → Linear(16, 3) → Output (3 classes)
```

## Dataset

Raw Iris data from HuggingFace is transformed at training time:

| Stage | Records | Description |
|-------|---------|-------------|
| Raw Iris | ~150 | All Iris records from the parquet file |
| After filter | ~130 | Records with `sepal_length >= 4.5` |
| Split | ~65 per agent | Filtered records partitioned across 2 agents |

## Running

```bash
ifed task test .
ifed task run .
```

## See also

- [Virtual datasets](../../docs/tasks/pytorch/virtual-datasets.md) — transformers and generators.
- [PyTorch datasets](../../docs/tasks/pytorch/datasets.md) — `field()` and `state()`.
- [pytorch-generator](../pytorch-generator/) — generator counterpart.
