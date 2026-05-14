# Batch Dataset Transforms

## Design

### New field syntax

Fields are declared using type descriptors directly:

```python
class MyDataset(Dataset):
    count    = Int
    name     = String
    score    = Float
    features = Float[42]   # vector of size 42
    flags    = Bool
    ids      = Int[10]     # vector of size 10
```

`Float`, `Int`, `String`, `Bool` are type descriptors. Subscript (`[size]`) produces a vector field.

### Batch converters and generators

Transforms are defined as **top-level free functions** or **classes with `__call__`**, discovered by return type annotation.

**Free function** — for stateless transforms:

```python
def convert(source: Raw) -> Features:
    numerics = torch.stack([f.value for f in source.fields() if f.dtype == float])
    return Features(xb=numerics, y=source.target.float())
```

**Class** — when `__init__` must capture state (e.g. frozen preprocessor weights loaded tool-side, baked into the compiled artifact):

```python
class FeaturesConverter:
    def __init__(self):
        self.means = torch.load("assets/means.pt")
        self.scales = torch.load("assets/scales.pt")

    def __call__(self, source: Raw) -> Features:
        numerics = torch.stack([f.value for f in source.fields() if f.dtype == float])
        xb = torch.nan_to_num((numerics - self.means) / self.scales)
        return Features(xb=xb, y=source.target.float())
```

**Generator** — produces data from nothing:

```python
def generate() -> Synthetic:
    ...
```

### Discovery

The framework scans all top-level callables in `plan.py`:

- Inspects return type annotation — must be a `Dataset` subclass
- Inspects parameter annotations — determines source dataset (or no source for generators)
- Wires the conversion chain by tracing backward from `forward()`/`loss()` parameter types
- Fails on ambiguity (multiple converters for the same target) or missing links

### Conversion chains

Chains of arbitrary length are supported. The framework resolves the full pipeline:

```python
class Raw(Dataset):
    target = Bool

class Cleaned(Dataset):
    features = Float[130]
    target = Bool

class Features(Dataset):
    xb = Float[42]
    xc = Int[88]
    y = Float

def clean(source: Raw) -> Cleaned:
    ...

def featurize(source: Cleaned) -> Features:
    ...

class Model(nn.Module):
    def forward(self, data: Features):
        ...
```

Resolved pipeline: `Raw → clean → Cleaned → featurize → Features → training`

Fail if there's a cycle, a missing link, or ambiguity at any step.

### Batch dataset access

Converters receive the **entire source dataset** as the Dataset object itself (not a Record). Fields are column tensors:

- Explicitly declared fields → typed attributes, shape `[N]` or `[N, size]`
- Undeclared fields → discoverable via `fields()` method

```python
class Raw(Dataset):
    target = Bool  # explicitly typed, accessible as source.target

# source.target       → Tensor[N]
# source.fields()     → list of FieldRef(name, dtype, value) for ALL columns
```

### Dynamic field discovery via `fields()`

For large schemas (100+ columns), fields don't need to be declared individually. The underlying dataset already carries column names and types. At load time:

- Explicitly declared fields are accessible as typed attributes
- All columns (declared and undeclared) are accessible through `fields()`

```python
class FieldRef:
    name: str      # column name
    dtype: type    # int, float, str, bool
    value: Tensor  # [N] or [N, size]
```

This allows iterating, filtering by dtype, and batch-processing hundreds of columns without declaring each one.

### Output construction

Converters return the target dataset by constructing it with batch tensors:

```python
def convert(source: Raw) -> Features:
    ...
    return Features(xb=xb_tensor, xc=xc_tensor, y=y_tensor)
```

### Compilation

- Free functions → `torch.jit.script(fn)`
- Classes with `__call__` → `__init__` runs tool-side, then `torch.jit.script(instance)` captures state into the compiled artifact; `__call__` runs agent-side

### Lifecycle

1. **Tool side** (`ifed task run`): framework discovers converters, runs `__init__` if class-based, compiles via `torch.jit.script`, serializes to `.pt` artifact
2. **Agent side**: loads compiled converter, loads source dataset (all columns available via `fields()`), runs converter to produce target dataset tensors, feeds into training

## Full example

```python
import torch
from ifed import Dataset, Float, Int

class TelemetryRaw(Dataset):
    target = Bool
    # 130 other columns discovered automatically from the underlying dataset

class TelemetryFeatures(Dataset):
    xb = Float[42]
    xc = Int[88]
    y = Float

class TelemetryFeaturesConverter:
    def __init__(self):
        self.means = torch.load("assets/means.pt")
        self.scales = torch.load("assets/scales.pt")

    def __call__(self, source: TelemetryRaw) -> TelemetryFeatures:
        numerics = torch.stack([f.value for f in source.fields() if f.dtype == float])
        xb = torch.nan_to_num((numerics - self.means) / self.scales)
        xc = torch.stack([f.value for f in source.fields() if f.dtype == str])
        y = source.target.float()
        return TelemetryFeatures(xb=xb, xc=xc, y=y)

class Model(torch.nn.Module):
    def __init__(self):
        super().__init__()
        self.net = torch.nn.Linear(42 + 88, 1)

    def forward(self, data: TelemetryFeatures):
        x = torch.cat([data.xb, data.xc.float()], dim=1)
        return self.net(x)

    def loss(self, output, data: TelemetryFeatures):
        return torch.nn.functional.binary_cross_entropy_with_logits(output.squeeze(), data.y)

    @staticmethod
    def federate():
        return FederateConfig(epochs=5, batch_size=64, lr=0.001)
```
