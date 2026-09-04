# Model

[IFED](../../../README.md) / [Docs](../../README.md) / [Tasks](../README.md) / [PyTorch](README.md) / Model

A PyTorch plan defines exactly **one** `FederatedModel` subclass. The model declares its training config in the constructor, turns raw datasets into training tensors in `source()`, and defines `forward()`, `loss()`, `load()`, and `dump()`.

This page assumes you know PyTorch — we focus on what is non-obvious about IFED's compilation and execution.

## Minimal model

```python
import torch
import torch.nn as nn
from typing import Dict, NamedTuple
from ifed import Dataset, Float, Integer, FederatedModel, Flow, Optimizer, MetricsBundle, load_params, dump_params

class AgentState(NamedTuple):
  params: Dict[str, torch.Tensor]
  metrics: MetricsBundle

class Iris(Dataset):
  sepal_length = Float()
  sepal_width = Float()
  petal_length = Float()
  petal_width = Float()
  species = Integer()

class IrisClassifier(FederatedModel):
  def __init__(self):
    super().__init__(
      flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01, momentum=0.9)),
      batch_size=32,
    )
    self.fc1 = nn.Linear(4, 16)
    self.fc2 = nn.Linear(16, 3)

  def source(self, iris: Iris) -> Dict[str, torch.Tensor]:
    features = torch.stack([
      iris.sepal_length.tensor(), iris.sepal_width.tensor(),
      iris.petal_length.tensor(), iris.petal_width.tensor(),
    ], dim=1)
    return {"features": features, "label": iris.species.tensor()}

  def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    return self.fc2(torch.relu(self.fc1(data["features"])))

  def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    return torch.nn.functional.cross_entropy(output, data["label"].long())

  def load(self, state: AgentState) -> None:
    load_params(state.params)

  def dump(self) -> AgentState:
    sc: Dict[str, float] = {}
    hist: Dict[str, List[float]] = {}
    return AgentState(params=dump_params(), metrics=MetricsBundle(scalars=sc, histograms=hist))
```

## Subclass `FederatedModel`, not `nn.Module`

The model extends `ifed.FederatedModel` (itself an `nn.Module` subclass). Declare the training config by calling `super().__init__()` with a `flow` and an optional `batch_size`:

```python
def __init__(self):
  super().__init__(
    flow=Flow.Train(optimizer=Optimizer.Adam(lr=1e-3), local_epochs=3),
    batch_size=64,
  )
  self.fc = nn.Linear(10, 1)
```

Config lives in the constructor. See [federate config](federate-config.md) for every `Flow` and optimizer option.

## `source()`: raw data → training tensors

The model does **not** receive raw dataset columns in `forward()`. Instead, `source()` is the single place that turns the agent's datasets into the `Dict[str, Tensor]` the model trains on:

```python
def source(self, iris: Iris) -> Dict[str, torch.Tensor]:
  ...
  return {"features": ..., "label": ...}
```

Key properties:

- **Runs once per round**, before training, under `torch.no_grad()` in `model.eval()` mode, over the agent's **entire** local dataset.
- Returns a `Dict[str, Tensor]` where every value has the same first dimension `N` (the record count). The dict is then split into train/test (when evaluation is configured) and sliced batch-by-batch.
- Each batch dict — the same keys, sliced to the batch indices — is what `forward()`, `loss()`, and `evaluate()` receive.

Inside `source()` you work with **typed columns**, not raw tensors. Annotating a parameter with a `Dataset` subclass (`iris: Iris`) makes `iris.<field>` a column object; call `.tensor()` for the underlying tensor. The column API supports null handling, scaling, categorical encoding, joins, and filtering — see [datasets](datasets.md) and [transforming data in `source()`](virtual-datasets.md).

You can declare multiple datasets — `source(self, traj: Trajectory, aux: Baseline)` — and each is bound by name as its own column object. IFED does **not** align them for you: each arrives with its own independent row count and ordering. It is your job to reconcile them inside `source()` — typically `traj.join(aux, on="id", how="inner")`, or index-wise slicing only if you can guarantee row `i` corresponds across datasets — and return a single `Dict[str, Tensor]` whose values share one first dimension `N`. See [pitfalls](pitfalls.md#multi-dataset-alignment).

## `forward()` / `loss()` / `evaluate()` take `Dict[str, Tensor]`

These methods operate on the batch dict produced by `source()`:

```python
def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor: ...
def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor: ...
def evaluate(self, output, data: Dict[str, torch.Tensor], ctx: EvalContext) -> None: ...
```

`data["features"]` is whatever you put under that key in `source()`. There is no automatic field binding here — the keys are yours.

## Loading pretrained weights in `__init__`

`__init__` is the single contract for model setup — both architecture and loaded weights. Pretrained or frozen weights can be loaded inline with plain `torch.load(...)`:

```python
class DPOModel(FederatedModel):
  def __init__(self):
    super().__init__(flow=Flow.Train(optimizer=Optimizer.AdamW(lr=1e-3)))
    self.ref_fc1 = nn.Linear(16, 16)
    self.ref_fc1.load_state_dict(torch.load("ref_fc1.pt", weights_only=True))
    for p in self.ref_fc1.parameters():
      p.requires_grad_(False)
```

The loaded values become part of the compiled `model.pt` artifact. To capture those weights into `ServerState` as well, instantiate the model inside `init()` — the `init` callback does not receive the model. See [external weights](external-weights.md).

## TorchScript constraints

`source()`, `forward()`, `loss()`, and `evaluate()` are compiled to TorchScript via `torch.jit.script`, so their bodies must use only [TorchScript-supported operations](https://pytorch.org/docs/stable/jit.html):

- Plain tensor ops, `torch.nn.functional` calls, control flow with explicit types.
- No `torch.distributions`. No external Python imports. No mutable Python lists in hot paths.
- Submodules are `nn.Linear`, `nn.Conv*`, etc. — no custom `nn.Module` helpers (see [pitfalls](pitfalls.md#flat-layers)).
- Inside `source()` you may additionally call the IFED column methods (`.tensor()`, `.to_categorical()`, `.robust_scale()`, `raw.filter(...)`, …) — these are registered libtorch ops.

If a method fails to script, the error surfaces on `ifed task play`. Fix the body until `ifed task play` runs cleanly.

## Method lifecycle

Model methods run at different phases — some on the task creator's machine, some on the server, some on agents.

### Compile time (`ifed task run` / `ifed task play`)

Runs locally on the task creator's machine.

| Method | What happens |
|---|---|
| `__init__()` | Instantiates the model. Architecture is defined, the training config is registered, pretrained weights are loaded (if any). The resulting state becomes the compiled `model.pt` artifact. |

### Server side

Plain Python — no TorchScript constraints. `prepare`, `aggregate`, and `finalize` run in the executor service each iteration; `init` runs once at compile time in the tool.

| Callback | What happens |
|---|---|
| `init()` | Compile time, in the tool. Runs in the input directory (`--input`, `task.yaml`'s `init:`, else the plan directory), returns the first iteration's `ServerState` (shipped with the task). |
| `prepare(server_state)` | Splits server state into `(AgentState, InterState)`. `AgentState` is sent to agents. |
| `aggregate(agent_states)` | Combines all agent results into `AggrState` (e.g., FedAvg). |
| `finalize(aggr_state, inter_state)` | Produces the next iteration's `ServerState`. |

### Agent side (each iteration)

Runs in the C++ training loop (or Python eager mode during `ifed task play`). All model methods below are TorchScript-compiled.

```
load(agent_state)                        ← restore weights from server
source(datasets) → Dict[str, Tensor]     ← once, no_grad, over the full dataset

if evaluate is configured:
  split source output → TRAIN (first N×(1−frac)) + TEST (rest)

[BEFORE_TRAIN]  evaluate on TEST split   ← optional, see below
for each epoch:
  for each batch in TRAIN split:
    output = forward(batch)
    loss   = loss(output, batch)
    backward + optimizer step
  [AFTER_EPOCH] evaluate on TEST split   ← optional
[AFTER_TRAIN]   evaluate on TEST split   ← optional

dump() → AgentState                      ← pack weights + metrics for server
```

| Method | Signature | Called when |
|---|---|---|
| `load(self, state)` | `state` is the `AgentState` from `prepare()` | Once, at the start of each round |
| `source(self, data: Dataset, ...)` | Dataset-typed params, returns `Dict[str, Tensor]` | Once, before training |
| `forward(self, data: Dict[str, Tensor])` | Batch dict, returns `Tensor` | Every training batch + every evaluate batch |
| `loss(self, output, data: Dict[str, Tensor])` | Forward output + batch dict | Every training batch only |
| `evaluate(self, output, data, ctx)` | Forward output + batch dict + `EvalContext` (stage + epoch) | Test-split batches at configured stages |
| `dump(self) -> AgentState` | Returns packed weights + metrics | Once, at the end of each round |

**Shuffle.** When `shuffle=True` (default), train indices are randomly permuted each epoch. Test indices are always sequential.

## Evaluation

Define `evaluate()` to collect metrics on held-out test data. The framework calls it under `torch.no_grad()` in `model.eval()` mode at the stages you configure. The idiomatic approach is a [metrics accumulator](metrics.md):

```python
from ifed import EvalStage, EvalContext, MulticlassMetrics

class IrisClassifier(FederatedModel):
  def __init__(self):
    super().__init__(...)
    self.metrics = MulticlassMetrics(num_classes=3)

  def evaluate(self, output: torch.Tensor, data: Dict[str, torch.Tensor],
               ctx: EvalContext) -> None:
    self.metrics.update(output, data["label"].long(), ctx)

  def dump(self) -> AgentState:
    return AgentState(params=dump_params(), metrics=self.metrics.collect())
```

**Signature:** `evaluate(self, output, data, ctx: EvalContext)`. The `output` is the return value of `forward()` on the same batch — no redundant forward call. `ctx` is an `EvalContext(stage, epoch)`: `ctx.stage` tells you which phase is running and `ctx.epoch` is the epoch index (`-1` when not epoch-scoped). Pass `ctx` straight to a metrics accumulator to namespace keys by phase.

See [evaluation](../../features/evaluation.md) for stages and [metrics](metrics.md) for accumulators and server-side aggregation.

## The `loss()` method

The model **must** define a `loss(self, output, data)` method. The first positional parameter after `self` is the model output (your `forward()` return value); `data` is the batch dict.

```python
# Classification
def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
  return torch.nn.functional.cross_entropy(output, data["label"].long())

# Regression
def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
  return torch.nn.functional.mse_loss(output.squeeze(), data["target"])

# Custom (regularization etc.)
def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
  ce = torch.nn.functional.cross_entropy(output, data["label"].long())
  l1 = self.fc1.weight.abs().mean()
  return ce + 0.001 * l1
```

`loss()` is TorchScript-compiled. The `@torch.jit.export` decorator is added automatically — do not add it yourself.

## `load()` / `dump()`

The model **must** define both:

- `load(self, state) -> None` — restore the model from the `AgentState` produced by `prepare()`. Typically `load_params(state.params)` plus any custom buffer resets. `state`'s field names are yours.
- `dump(self) -> AgentState` — pack weights (and metrics) into the `AgentState` shipped back to the server. The return annotation must be your `AgentState` class. `dump_params()` returns the trainable weights — or **gradients** when the flow uses FedSGD (`optimizer=None`).

> The method must be named `dump`, not `save` — `save` is reserved by the TorchScript module serializer.

## RL: build the context in `source()`

For reinforcement learning, the per-record auxiliary tensors (advantages, reference log-probs) are computed in `source()` and returned as extra keys in the dict. Because `source()` runs once per round under `no_grad` over the full dataset, it is the natural place for this. See [RL recipes](rl-recipes.md).

## Server callbacks — `init`/`prepare`/`aggregate`/`finalize`

Outside the model class, `plan.py` defines four module-level callbacks. `prepare`, `aggregate`, and `finalize` run on the server each iteration; `init` runs at compile time in the tool. All are plain Python (embedded CPython) — TorchScript constraints don't apply. See [server callbacks](server-callbacks.md).

## See also

- [Datasets](datasets.md) — `Dataset` subclasses, column descriptors, and the `source()` column API.
- [Federate config](federate-config.md) — `Flow`, optimizer, batch size, local epochs.
- [Metrics](metrics.md) — accumulators and aggregation helpers.
- [External weights](external-weights.md) — `torch.load(...)` in `__init__` to bake pretrained / frozen weights into `model.pt`.
- [Pitfalls](pitfalls.md) — TorchScript-specific gotchas.
