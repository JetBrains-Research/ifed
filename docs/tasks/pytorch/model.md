# Model

[IFED](../../../README.md) / [Docs](../../README.md) / [Tasks](../README.md) / [PyTorch](README.md) / Model

A PyTorch plan defines exactly **one** `nn.Module` subclass. The model declares which datasets it consumes via type annotations, defines a `loss()` method, and a `@staticmethod federate()` returning a `FederateConfig`.

This page assumes you know PyTorch — we focus on what is non-obvious about IFED's compilation and binding.

## Minimal model

From [`examples/pytorch-iris-classification/plan.py`](../../../examples/pytorch-iris-classification/README.md):

```python
import torch
import torch.nn as nn
from ifed import Dataset, field, FederateConfig, Optimizer

class Iris(Dataset):
  sepal_length = field(float)
  sepal_width = field(float)
  petal_length = field(float)
  petal_width = field(float)
  species = field(int)

class IrisClassifier(nn.Module):
  def __init__(self):
    super().__init__()
    self.fc1 = nn.Linear(4, 16)
    self.fc2 = nn.Linear(16, 3)

  def forward(self, data: Iris) -> torch.Tensor:
    x = torch.cat([
      data.sepal_length.unsqueeze(1), data.sepal_width.unsqueeze(1),
      data.petal_length.unsqueeze(1), data.petal_width.unsqueeze(1),
    ], dim=1)
    return self.fc2(torch.relu(self.fc1(x)))

  def loss(self, output: torch.Tensor, data: Iris) -> torch.Tensor:
    return torch.nn.functional.cross_entropy(output, data.species.long())

  @staticmethod
  def federate() -> FederateConfig:
    return FederateConfig(optimizer=Optimizer.Sgd(lr=0.01, momentum=0.9))
```

## Signature-driven data binding

This is the part most likely to surprise. The model does **not** receive raw input/target tensors. Instead, methods declare which datasets they consume by **type-annotating parameters with a `Dataset` subclass**:

```python
def forward(self, data: Iris) -> torch.Tensor: ...
def loss(self, output: torch.Tensor, data: Iris) -> torch.Tensor: ...
```

At plan compile time (`compile_plan.py`), the compiler:

1. Inspects `forward()` and `loss()` parameter type hints.
2. For each parameter typed `Iris`, generates `forward_params=["Iris"]` and `loss_params=["Iris"]` in `config.json`.
3. Rewrites the method bodies so `data.sepal_length` is unpacked from a flat `(name, tensor)` dict at the TorchScript boundary.

The result: at runtime each batch is materialized as an object whose attributes are the dataset's tensor columns. `data.sepal_length` is a `[batch_size]` tensor of `float32`. `data.species` is `[batch_size]` of `int64`.

You can declare multiple datasets — `forward(self, traj: Trajectory, aux: Baseline)` — and they are all bound by name.

## Loading pretrained weights in `__init__`

`__init__` is the single contract for model setup — both architecture
and loaded weights. Pretrained or frozen weights can be loaded inline
with plain `torch.load(...)`:

```python
from pathlib import Path

class DPOModel(nn.Module):
  def __init__(self):
    super().__init__()
    self.ref_fc1 = nn.Linear(16, 16)
    self.ref_fc1.load_state_dict(
      torch.load("ref_fc1.pt", weights_only=True)
    )
    for p in self.ref_fc1.parameters():
      p.requires_grad_(False)
```

`torch.jit.script` captures the loaded tensor values into `model.pt`. The
server-side `init(model)` callback receives the same compiled model so
it can seed `ServerState` from the same weights. See [external
weights](external-weights.md).

## TorchScript constraints

Because `forward()` and `loss()` are compiled to TorchScript via `torch.jit.script`, the body of each method must use only [TorchScript-supported operations](https://pytorch.org/docs/stable/jit.html):

- Plain tensor ops, `torch.nn.functional` calls, control flow with explicit types.
- No `torch.distributions`. No external Python imports. No mutable Python lists in hot paths.
- Submodules are `nn.Linear`, `nn.Conv*`, etc. — no custom `nn.Module` helpers (the compiler's preamble does not see them; see [pitfalls](pitfalls.md#flat-layers)).

If a method body fails to script, the `ifed task new` workflow surfaces the error on `ifed task test`. Fix the body until `test()` runs cleanly.

## The `loss()` method

The model **must** define a `loss(self, output, ...)` method. It is the only way to declare a loss — there is no config-level loss field. The first positional parameter after `self` is the model output (your `forward()` return value); subsequent parameters are dataset bindings (typed) and optionally a context object whose type is the return type of `preprocess()` (RL only — see [RL recipes](rl-recipes.md)).

Common shapes:

```python
# Classification
def loss(self, output: torch.Tensor, data: Iris) -> torch.Tensor:
  return torch.nn.functional.cross_entropy(output, data.species.long())

# Regression
def loss(self, output: torch.Tensor, data: Iris) -> torch.Tensor:
  return torch.nn.functional.mse_loss(output.squeeze(), data.sepal_width.float())

# Custom (regularization etc.)
def loss(self, output: torch.Tensor, data: Iris) -> torch.Tensor:
  ce = torch.nn.functional.cross_entropy(output, data.species.long())
  l1 = self.fc1.weight.abs().mean()
  return ce + 0.001 * l1
```

`loss()` is also TorchScript-compiled. The `@torch.jit.export` decorator is added automatically — do not add it yourself.

## The `federate()` config

A `@staticmethod federate() -> FederateConfig` declares optimizer and training hyperparameters. See [federate config](federate-config.md) for all fields.

## RL: `preprocess()`

For reinforcement learning, the model can additionally define `preprocess(self, data: Foo) -> SomeContext`. `SomeContext` is a plain `@dataclass` with all fields typed `torch.Tensor`; the compiler reads the return annotation to know which class is the context. `preprocess()` runs once per round under `torch.no_grad()` and produces per-record auxiliary tensors (advantages, frozen-ref log-probs, …) that are sliced batch-by-batch and passed to `loss()`.

See [RL recipes](rl-recipes.md) for the PPO / DPO / DRPO patterns.

## Server-side `init`/`prepare`/`aggregate`/`finalize`

Outside the model class, `plan.py` defines four module-level callbacks that run on the server. They are plain Python (run in embedded CPython) — TorchScript constraints don't apply. See [server callbacks](server-callbacks.md).

## See also

- [Datasets](datasets.md) — `Dataset` subclasses and `Foo.Record` NamedTuples.
- [Federate config](federate-config.md) — optimizer, batch size, local epochs.
- [External weights](external-weights.md) — `torch.load(...)` in `__init__` to bake pretrained / frozen weights into `model.pt`.
- [Pitfalls](pitfalls.md) — TorchScript-specific gotchas.
- [Examples](../../examples/README.md) — every example follows this pattern.
