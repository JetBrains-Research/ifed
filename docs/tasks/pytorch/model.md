# Model

[IFED](../../../README.md) / [Docs](../../README.md) / [Tasks](../README.md) / [PyTorch](README.md) / Model

A PyTorch plan defines exactly **one** `nn.Module` subclass. The model declares which datasets it consumes via type annotations, defines a `loss()` method, and a `@staticmethod federate()` returning a `FederateConfig`.

This page assumes you know PyTorch — we focus on what is non-obvious about IFED's compilation and binding.

## Minimal model

From [`examples/pytorch-iris-classification/plan.py`](../../../examples/pytorch-iris-classification/README.md):

```python
import torch
import torch.nn as nn
from ifed import Dataset, field, FederateConfig, Flow, Optimizer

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
    return FederateConfig(
      flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01, momentum=0.9)),
    )
```

## Signature-driven data binding

This is the part most likely to surprise. The model does **not** receive raw input/target tensors. Instead, methods declare which datasets they consume by **type-annotating parameters with a `Dataset` subclass**:

```python
def forward(self, data: Iris) -> torch.Tensor: ...
def loss(self, output: torch.Tensor, data: Iris) -> torch.Tensor: ...
```

At runtime each batch is materialized as an object whose attributes are the dataset's tensor columns. `data.sepal_length` is a `[batch_size]` tensor of `float32`. `data.species` is `[batch_size]` of `int64`.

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

The loaded values become part of the compiled `model.pt` artifact.
The server-side `init(model)` callback receives the same model so it
can seed `ServerState` from the same weights. See [external
weights](external-weights.md).

## TorchScript constraints

Because `forward()` and `loss()` are compiled to TorchScript via `torch.jit.script`, the body of each method must use only [TorchScript-supported operations](https://pytorch.org/docs/stable/jit.html):

- Plain tensor ops, `torch.nn.functional` calls, control flow with explicit types.
- No `torch.distributions`. No external Python imports. No mutable Python lists in hot paths.
- Submodules are `nn.Linear`, `nn.Conv*`, etc. — no custom `nn.Module` helpers (see [pitfalls](pitfalls.md#flat-layers)).

If a method body fails to script, the `ifed task new` workflow surfaces the error on `ifed task test`. Fix the body until `test()` runs cleanly.

## Method lifecycle

Model methods run at different phases — some on the task creator's machine, some on the server, some on agents.

### Compile time (`ifed task new`)

Runs locally on the task creator's machine.

| Method | What happens |
|---|---|
| `__init__()` | Instantiates the model. Architecture is defined, pretrained weights are loaded (if any). The resulting state becomes the compiled `model.pt` artifact. |
| `federate()` | Called to extract training config (optimizer, batch size, evaluate settings). Must be a `@staticmethod` returning `FederateConfig`. |

### Server side (each iteration)

Runs in the executor service. Plain Python — no TorchScript constraints.

| Callback | What happens |
|---|---|
| `init(model)` | First iteration only. Receives the compiled model, returns initial `ServerState`. |
| `prepare(server_state)` | Splits server state into `(AgentState, InterState)`. `AgentState` is sent to agents. |
| `aggregate(agent_states)` | Combines all agent results into `AggrState` (e.g., FedAvg). |
| `finalize(aggr_state, inter_state)` | Produces the next iteration's `ServerState`. |

### Agent side (each iteration)

Runs in the C++ training loop (or Python eager mode during `ifed task test`). All model methods below are TorchScript-compiled.

```
load(agent_state)                        ← restore weights from server

if evaluate is configured:
  split dataset → TRAIN (first N×(1−frac)) + TEST (rest)

[BEFORE_TRAIN]  evaluate on TEST split   ← optional, see below
for each epoch:
  for each batch in TRAIN split:
    output  = forward(batch)
    loss    = loss(output, batch)
    backward + optimizer step
  [AFTER_EPOCH] evaluate on TEST split   ← optional
[AFTER_TRAIN]   evaluate on TEST split   ← optional

dump() → AgentState                      ← pack weights + metrics for server
```

| Method | Signature | Called when |
|---|---|---|
| `load(self, state)` | `state` is the `AgentState` from `prepare()` | Once, at the start of each round |
| `forward(self, data: Dataset)` | Dataset-typed params, returns `Tensor` | Every training batch + every evaluate batch |
| `loss(self, output, data: Dataset)` | Forward output + dataset params | Every training batch only |
| `evaluate(self, output, data: Dataset, stage: EvalStage)` | Forward output + dataset params + stage flag | Test-split batches at configured stages |
| `dump(self) -> AgentState` | Returns packed weights + metrics | Once, at the end of each round |

**Shuffle.** When `shuffle=True` (default), train indices are randomly permuted each epoch. Test indices are always sequential.

## Evaluation

Define `evaluate()` to collect metrics (accuracy, loss, etc.) on held-out test data. The framework calls it under `torch.no_grad()` in `model.eval()` mode at the stages you configure.

```python
from ifed import EvalStage

class IrisClassifier(nn.Module):
  def __init__(self):
    super().__init__()
    ...
    self.register_buffer("acc_sum", torch.zeros(1))
    self.register_buffer("n", torch.zeros(1))

  def evaluate(self, output: torch.Tensor, data: Iris, stage: EvalStage) -> None:
    pred = output.argmax(dim=-1)
    self.acc_sum += (pred == data.species.long()).sum().float()
    self.n += float(data.species.numel())
```

**Signature:** `evaluate(self, output, <dataset_params>, stage)`. The `output` parameter is the return value of `forward()` on the same batch — no redundant forward call needed. Dataset parameters use the same signature-driven binding as `forward()`. The `stage` parameter tells you which phase is running; the compiler rewrites the `EvalStage` annotation to `int` for TorchScript.

**Stages** (`EvalStage` is an `IntFlag` — combine with `|`):

| Stage | Value | When | Typical use |
|---|---|---|---|
| `BEFORE_TRAIN` | 1 | Before any SGD | Baseline metrics on incoming weights |
| `AFTER_EPOCH` | 2 | After each epoch | Track convergence during training |
| `AFTER_TRAIN` | 4 | After all epochs | Final metrics for this round |

**Buffers.** Use `register_buffer` for accumulators (not parameters). Zero them in `load()`, read them in `dump()`. Buffers are agent-local — they don't enter the federated state.

**Configuration:**

```python
@staticmethod
def federate() -> FederateConfig:
  return FederateConfig(
    flow=Flow.Train(
      optimizer=Optimizer.Sgd(lr=0.01),
      evaluate=Flow.Train.Evaluate(
        stage=EvalStage.AFTER_TRAIN,
        dataset_frac=0.2,
      ),
    ),
  )
```

See [federate config](federate-config.md) for all fields.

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
