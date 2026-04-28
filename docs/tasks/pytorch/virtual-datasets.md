# Virtual datasets

[IFED](../../../README.md) / [Docs](../../README.md) / [Tasks](../README.md) / [PyTorch](README.md) / Virtual datasets

A virtual dataset is a `Dataset` subclass with a `make()` method that produces records on the fly. Two flavors:

- **Transformer** — `make(self, r: Source.Record)` reads a base dataset record by record and emits a derived one.
- **Generator** — `make(self)` produces records out of thin air; no base dataset needed.

In both cases, returning `None` filters / stops emission.

## Transformer

From [`examples/pytorch-transformer/plan.py`](../../../examples/pytorch-transformer/README.md):

```python
from ifed import Dataset, field, state

class Iris(Dataset):
  sepal_length = field(float)
  sepal_width = field(float)
  petal_length = field(float)
  petal_width = field(float)
  species = field(int)

class Features(Dataset):
  features = field(float, size=4)
  label = field(int)

  accepted = state(int)   # persists across make() calls

  def make(self, r: "Iris.Record") -> "Optional[Features.Record]":
    if r.sepal_length.item() < 4.5:
      return None    # filter this record out

    self.accepted += 1
    return Features.Record(
      features=torch.stack([r.sepal_length, r.sepal_width, r.petal_length, r.petal_width]),
      label=r.species,
    )
```

Key points:

- Parameter `r` is annotated `"Iris.Record"` (string-quoted forward reference). The compiler picks up `Iris` from the dataset name, NOT the class.
- Return type is `"Optional[Features.Record]"`.
- Record construction uses `Features.Record(...)` — the auto-generated NamedTuple.
- `self.<state>` reads/writes builder state. The compiler rewrites `self.accepted` to a TorchScript-compatible attribute.

## Generator

From [`examples/pytorch-generator/plan.py`](../../../examples/pytorch-generator/README.md):

```python
class Synthetic(Dataset):
  x = field(float, size=4)
  label = field(int)

  counter = state(int)
  limit = state(int)

  def make(self) -> "Optional[Synthetic.Record]":
    if self.counter >= 50:
      return None    # stop generating

    self.counter += 1
    x = torch.randn(4)
    label = torch.tensor(1 if x.sum().item() > 0 else 0)
    return Synthetic.Record(x=x, label=label)
```

Key points:

- No source-record parameter — `make(self)` only.
- Returning `None` stops generation for that agent.
- The generator runs to completion (or to the safety cap) before training starts.

### Generator hard limit

To prevent a runaway generator from filling memory, IFED caps the total number of generated records at `IFED_GENERATOR_LIMIT` (default `10000`). Set the env var on the agent to change this:

```bash
IFED_GENERATOR_LIMIT=100000 ifed agent http://localhost:8080 ./store
```

## How builders are compiled

`compile_plan.py` does the heavy lifting:

1. The `make()` body is rewritten: `cls.X` and `self.X` references are normalized to `self.X`; `Features.Record(...)` constructor calls are rewritten to NamedTuple calls.
2. The result is wrapped in a generated `Builder(nn.Module)` shell and run through `torch.jit.script`.
3. The C++ training loop calls the scripted builder record-by-record. Filtering is signaled by an `IValue::isNone()` return.

Because the builder is TorchScript-compiled, the same constraints as `forward()`/`loss()` apply: tensor ops only, no Python distributions, no helper imports.

## Wiring into the plan

A virtual dataset is referenced in `forward()`/`loss()` by its class name, just like a physical dataset:

```python
class FeatureModel(nn.Module):
  def forward(self, data: Features) -> torch.Tensor: ...
  def loss(self, output, data: Features) -> torch.Tensor: ...
```

In `task.yaml`, you typically only declare the **base** physical dataset(s); the virtual dataset is computed on each agent automatically.

## Slicing physical sources

`slice` in `task.yaml` truncates a **physical** dataset to its first N records. Virtual datasets are not sliceable — to limit a transformer's input, slice its base; to limit a generator, return `None` from `make()`.

## See also

- [Datasets](datasets.md) — base class, `field()`, `state()`.
- [Model](model.md) — signature-driven binding picks up virtual datasets transparently.
- [Pitfalls](pitfalls.md) — name shadowing of `state()`, multi-dataset alignment.
- [task.yaml](../task-yaml.md#datasets) — `datasets:` requirements.
- Example: [`examples/pytorch-transformer/`](../../../examples/pytorch-transformer/README.md), [`examples/pytorch-generator/`](../../../examples/pytorch-generator/README.md).
