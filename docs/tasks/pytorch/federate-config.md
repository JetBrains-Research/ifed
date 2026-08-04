# Federate config

[IFED](../../../README.md) / [Docs](../../README.md) / [Tasks](../README.md) / [PyTorch](README.md) / Federate config

The per-task training config (flow, optimizer, batch size, evaluation) is declared in the model constructor by calling `super().__init__(...)`:

```python
from ifed import FederatedModel, Flow, Optimizer, TrainEvaluate, EvalStage

class IrisClassifier(FederatedModel):
  def __init__(self):
    super().__init__(
      flow=Flow.Train(
        optimizer=Optimizer.Sgd(lr=0.01, momentum=0.9),
        evaluate=TrainEvaluate(stage=EvalStage.AFTER_TRAIN, dataset_frac=0.2),
      ),
      batch_size=32,
    )
    self.fc1 = nn.Linear(4, 16)
    self.fc2 = nn.Linear(16, 3)
```

`FederatedModel.__init__` registers the config via `super().__init__(...)`.

## `super().__init__()` arguments

| Argument | Type | Default | Description |
|---|---|---|---|
| `flow` | `Flow.Train` / `Flow.Evaluate` / `Flow.Collect` | — | What the agent does each round. See below. |
| `batch_size` | `int` or `None` | `None` | Mini-batch size. `None` = the whole `source()` output in one batch. |

## Flows

| Flow | Agent behavior |
|---|---|
| `Flow.Train(...)` | Run `source()`, then train (`forward` → `loss` → backward → optimizer step), with optional evaluation. |
| `Flow.Evaluate()` | Run `source()` then `evaluate()` only — no training. Requires an `evaluate()` method. |
| `Flow.Collect()` | Run `source()` and `dump()` only — no `forward`/`loss`/`evaluate`. Use for collecting statistics (e.g. computing per-agent feature medians/vocabularies). The model must **not** define `forward`/`loss`/`evaluate`. |

### `Flow.Train` fields

| Field | Type | Default | Description |
|---|---|---|---|
| `optimizer` | `Optimizer.*` or `None` | `None` | `None` selects FedSGD (the agent uploads raw gradients instead of weights — `dump_params` returns gradients). |
| `local_epochs` | `int` | `1` | Training passes per agent per round. Must be `1` for FedSGD. |
| `shuffle` | `bool` | `True` | Randomly permute train indices each epoch. |
| `evaluate` | `TrainEvaluate` or `None` | `None` | Evaluation config. `None` disables evaluation. |

### `TrainEvaluate`

`TrainEvaluate` is what turns on **in-training evaluation**. Pass it as `Flow.Train(evaluate=...)` and the agent will:

1. **Hold out a test split** — reserve `dataset_frac` of its `source()` records for evaluation instead of training.
2. **Run `evaluate()` at the chosen `stage`(s)** — e.g. before training, after each epoch, and/or after training — on that held-out split, accumulating metrics that flow back to the server.

Without it (`evaluate=None`, the default), the agent trains on all its data and reports no evaluation metrics.

| Field | Type | Description |
|---|---|---|
| `stage` | `EvalStage` | When to run `evaluate()`. Combine flags with `\|`: `BEFORE_TRAIN \| AFTER_TRAIN`. |
| `dataset_frac` | `float` | Fraction of records held out for the test split. Must be in `(0, 1)`. |

Both fields are required. The split is positional: the first `N × (1 − dataset_frac)` records from `source()` train, the rest evaluate.

An agent with too few records to leave at least one held-out record (a single record, at any `dataset_frac`) trains but evaluates nothing, so it reports no evaluation metrics. If its peers do, `aggregate_metrics` rejects the ragged bundle — see [pitfalls](pitfalls.md#every-agent-must-report-the-same-metric-keys).

#### `EvalStage` flags

| Flag | Value | When |
|---|---|---|
| `NONE` | 0 | No stage prefix (for metrics tracked outside `evaluate()`, e.g. training loss). |
| `BEFORE_TRAIN` | 1 | Before any SGD |
| `AFTER_EPOCH` | 2 | After each epoch |
| `AFTER_TRAIN` | 4 | After all epochs |

See [model — evaluation](model.md#evaluation) and [metrics](metrics.md) for the `evaluate()` contract and accumulators.

## Optimizers

```python
Optimizer.Sgd(lr=0.01, momentum=0.0, weight_decay=0.0)
Optimizer.Adam(lr=0.001, beta1=0.9, beta2=0.999, weight_decay=0.0)
Optimizer.AdamW(lr=0.001, beta1=0.9, beta2=0.999, weight_decay=0.01)
```

All three accept `weight_decay`. `AdamW` decouples it (decoupled weight decay regularization, not added through the gradient).

### Why the optimizer still matters

In federated learning the optimizer does the **local** training — the per-round, on-agent descent that turns a batch of local data into a weight update. The server-side aggregation (e.g. FedAvg in `aggregate`) is a separate step that just averages those updates. So your choice of optimizer shapes the *quality of each agent's local update*, and better local updates aggregate into a better global model. That is true within a single round regardless of what crosses the round boundary:

- **Adaptive optimizers (Adam / AdamW)** estimate a per-parameter learning rate from the gradient moments collected over the round's batches and `local_epochs`. Even starting cold each round, this rescaling stabilizes and speeds local convergence — especially with sparse or badly-scaled gradients where a single global `lr` (plain SGD) struggles.
- **Momentum (SGD)** smooths gradient noise across the round's mini-batches, which helps when an agent runs many local steps per round.
- **Weight decay** is applied at *every* step, so it regularizes within the round no matter what — it never depends on cross-round state. `AdamW`'s decoupled decay generally regularizes more reliably than the L2-via-gradient form, which is why it is the common default for larger models.

> **What does not survive a round:** the agent builds a fresh optimizer at the start of every round and discards it at the end, so the *stateful buffers* — SGD momentum, Adam/AdamW running moments — reset each round. They only accumulate across the batches and `local_epochs` *within* a single round. Practical consequence: with very few local steps per round those buffers barely warm up, so the difference between optimizers shrinks; raise `local_epochs` (or train on larger local data) to let an adaptive optimizer pay off. Only the model weights (or gradients, for FedSGD) cross the round boundary — never the optimizer state.

## Frozen-parameter detection (auto)

If your model freezes part of its parameters with `requires_grad_(False)` (typical RL pattern: a frozen reference policy), frozen parameters are automatically excluded from the federated state. Agents never upload frozen weights — `dump_params(self)` and the server only see trainable parameters.

You don't need to configure this — the detection is automatic. Just freeze with `requires_grad_(False)`. See [RL recipes](rl-recipes.md) and [external weights](external-weights.md).

## See also

- [Model](model.md) — declaring config in `__init__`.
- [Metrics](metrics.md) — accumulators and aggregation.
- [GPU support](gpu.md) — combine with `gpu` in `task.yaml`.
- [task.yaml](../task-yaml.md) — task-level config (iterations, datasets).
