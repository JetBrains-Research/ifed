# Custom models and configuration

[PyTorch](../README.md) / [Reference](../sdk-reference.md) / Custom models and configuration

## Model

### `FederatedModel`

Base class for a custom agent lifecycle. Method snippets below belong inside such a model. Ordinary networks passed to builders remain `nn.Module` subclasses. See [custom models](../custom-models.md) for a complete example.

**`__init__(self, flow: Flow.Train | Flow.Evaluate | Flow.Collect, batch_size: int | None = None)`** — register the training config. Call from your subclass's `__init__`.

- `flow` — a `Flow.Train` / `Flow.Evaluate` / `Flow.Collect` instance.
- `batch_size` — batch size, or `None` for the whole `source()` output in one batch.

```python
class IrisClassifier(FederatedModel):
  def __init__(self):
    super().__init__(flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01)), batch_size=32)
    self.fc = nn.Linear(4, 3)
```

The methods below are **not** defined by the SDK — you implement them on your subclass. They form the agent-side contract the engine calls:

**`source(self, *datasets: Dataset) -> Dict[str, torch.Tensor]`** — turn raw `Dataset` objects into the training dict. Runs once per round, under `no_grad`, over the agent's full local data. See [transforming data](../virtual-datasets.md).

- `*datasets` — the raw `Dataset` instances your plan declares, typed by annotation (e.g. `raw: Iris`); one positional parameter per dataset. Omit entirely for generator-style synthetic data.
- **Returns** — the training batch dict; its keys are yours to choose and are what `forward`/`loss`/`evaluate` index into.

```python
def source(self, iris: Iris) -> Dict[str, torch.Tensor]:
  return {"features": iris.floats().tensors(), "label": iris.species.tensor()}
```

**`forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor`** — forward pass on one batch dict. TorchScript-compiled.

- `data` — one batch as a `Dict[str, torch.Tensor]`, sliced from your `source()` output.

```python
def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
  return self.fc(data["features"])
```

**`loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor`** — training loss for one batch. TorchScript-compiled.

- `output` — the tensor returned by `forward()` for this batch.
- `data` — the same batch dict passed to `forward()`.

```python
def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
  return F.cross_entropy(output, data["label"].long())
```

**`evaluate(self, output: torch.Tensor, data: Dict[str, torch.Tensor], ctx: EvalContext) -> None`** — optional; required when `Flow.Train(evaluate=...)` or `Flow.Evaluate()` is set. Runs on the held-out split during training, or all source rows for `Flow.Evaluate`; feed an accumulator. See [metrics](../metrics.md).

- `output` — the tensor returned by `forward()` on the held-out batch.
- `data` — the held-out batch dict.
- `ctx` — an `EvalContext(stage, epoch)`: `ctx.stage` is the `EvalStage` flag for this call (e.g. `AFTER_TRAIN`), `ctx.epoch` the epoch index (or `-1` when not epoch-scoped).

```python
def evaluate(self, output, data, ctx: EvalContext) -> None:
  self.metrics.update(output, data["label"].long(), ctx)
```

**`load(self, state: AgentState) -> None`** — restore weights received from the server at the start of a round.

- `state` — the `AgentState` the server sent for this round (`state.params`, `state.metrics`).

```python
def load(self, state: AgentState) -> None:
  load_params(state.params)
```

**`dump(self) -> AgentState`** — export trained weights (and metrics) back to the server. Must be named `dump`, not `save`.

```python
def dump(self) -> AgentState:
  return AgentState(params=dump_params(), metrics=self.metrics.collect())
```

---

## Configuration

See [federate config](../federate-config.md).

Builders and handwritten models validate configuration during construction and again
before serialization. `local_epochs` and `batch_size` require positive integers
(`batch_size=None` selects one full batch); booleans, strings and fractional counts
are rejected. `shuffle` requires a boolean, and evaluation stages require a nonzero
bitmask of `EvalStage` values.

### `Flow`

What the agent does each round. Passed as `super().__init__(flow=...)`.

**`Flow.Train(optimizer: Optimizer | None = None, local_epochs: int = 1, shuffle: bool = True, evaluate: TrainEvaluate | None = None)`** — train locally.

- `optimizer` — an `Optimizer.*` instance, or `None` for FedSGD (upload raw gradients).
- `local_epochs` — passes over local data per round (must be `1` for FedSGD).
- `shuffle` — permute train indices each epoch.
- `evaluate` — a `TrainEvaluate`, or `None` to disable evaluation.

```python
Flow.Train(optimizer=Optimizer.Adam(lr=1e-3), local_epochs=3,
           evaluate=TrainEvaluate(stage=EvalStage.AFTER_TRAIN, dataset_frac=0.2))
```

**`Flow.Evaluate()`** — run `source()` then `evaluate()` only, no training. Requires an `evaluate()` method.

```python
super().__init__(flow=Flow.Evaluate())
```

**`Flow.Collect()`** — run `source()` and `dump()` only (no `forward`/`loss`/`evaluate`). For collecting statistics like per-agent medians or vocabularies.

```python
super().__init__(flow=Flow.Collect())
```

### `Optimizer`

Local optimizers. Optimizer state (momentum, Adam moments) resets every round.

All optimizer values must be finite numbers, excluding booleans. Learning rate,
momentum and weight decay must be nonnegative; Adam/AdamW betas must be in `[0, 1)`.

**`Optimizer.Sgd(lr: float = 0.01, momentum: float = 0.0, weight_decay: float = 0.0)`**

- `lr` — learning rate.
- `momentum` — SGD momentum factor.
- `weight_decay` — L2 penalty coefficient.

```python
Optimizer.Sgd(lr=0.01, momentum=0.9)
```

**`Optimizer.Adam(lr: float = 0.001, beta1: float = 0.9, beta2: float = 0.999, weight_decay: float = 0.0)`**

- `lr` — learning rate.
- `beta1` — first-moment (mean) decay rate.
- `beta2` — second-moment (variance) decay rate.
- `weight_decay` — L2 penalty coefficient.

```python
Optimizer.Adam(lr=1e-3)
```

**`Optimizer.AdamW(lr: float = 0.001, beta1: float = 0.9, beta2: float = 0.999, weight_decay: float = 0.01)`** — Adam with decoupled weight decay.

- `lr` — learning rate.
- `beta1` — first-moment (mean) decay rate.
- `beta2` — second-moment (variance) decay rate.
- `weight_decay` — decoupled weight-decay coefficient.

```python
Optimizer.AdamW(lr=1e-3, weight_decay=0.01)
```

### `TrainEvaluate`

**`TrainEvaluate(stage: EvalStage, dataset_frac: float)`** — turns on in-training evaluation: holds out `dataset_frac` of records and runs `evaluate()` at the chosen `stage`(s). Both fields required.

- `stage` — `EvalStage` flag(s) for when `evaluate()` runs; combine with `|`.
- `dataset_frac` — fraction of local records strictly between 0 and 1 held out for evaluation.

```python
TrainEvaluate(stage=EvalStage.BEFORE_TRAIN | EvalStage.AFTER_TRAIN, dataset_frac=0.2)
```

### `EvalStage`

Bitmask of when `evaluate()` runs. Combine with `|`.

| Flag | Value | When |
|---|---|---|
| `EvalStage.NONE` | 0 | No stage prefix (for metrics tracked outside `evaluate()`). |
| `EvalStage.BEFORE_TRAIN` | 1 | Before the first epoch. |
| `EvalStage.AFTER_EPOCH` | 2 | After every epoch. |
| `EvalStage.AFTER_TRAIN` | 4 | After the last epoch. |

```python
stage = EvalStage.AFTER_EPOCH | EvalStage.AFTER_TRAIN
```

### `EvalContext`

**`EvalContext(stage: int, epoch=-1, is_before_train=False, is_after_epoch=False, is_after_train=False)`** — NamedTuple passed to metric accumulators so they can prefix keys by stage/epoch. `evaluate()` receives one directly as its `ctx` parameter.

- `stage` — the `EvalStage` for the keys being tracked.
- `epoch` — epoch index, or `-1` when not epoch-scoped.
- `is_before_train`, `is_after_epoch`, `is_after_train` — flags supplied by the runtime for use in compiled code; manually constructed contexts do not derive them automatically.

```python
def evaluate(self, output, data, ctx: EvalContext) -> None:
  self.metrics.update(output, data["label"].long(), ctx)
```

---

## Parameter helpers

**`load_params(params: Optional[Dict[str, torch.Tensor]]) -> None`** — restore incoming parameters inside a compiled model's `load()`. `None` retains the initial weights.

- `params` — the parameter dict received from the server (`state.params`).

```python
def load(self, state: AgentState) -> None:
  load_params(state.params)
```

**`dump_params() -> Dict[str, torch.Tensor]`** — return trainable parameters from a compiled model. With FedSGD (`optimizer=None`), returns gradients instead of weights. Frozen parameters (`requires_grad_(False)`) are elided by the compiler, so they never travel. Use inside `dump()`. These parameter helpers are agent-runtime operations, not ordinary eager Python state-dict utilities.


```python
def dump(self) -> AgentState:
  sc: Dict[str, float] = {}
  hist: Dict[str, List[float]] = {}
  return AgentState(params=dump_params(), metrics=MetricsBundle(scalars=sc, histograms=hist))
```

---
