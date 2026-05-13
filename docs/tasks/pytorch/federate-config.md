# Federate config

[IFED](../../../README.md) / [Docs](../../README.md) / [Tasks](../README.md) / [PyTorch](README.md) / Federate config

`FederateConfig` declares per-task training hyperparameters. It is returned from `Model.federate()`:

```python
from ifed import FederateConfig, Flow, Optimizer, EvalStage

class IrisClassifier(nn.Module):
  ...

  @staticmethod
  def federate() -> FederateConfig:
    return FederateConfig(
      flow=Flow.Train(
        optimizer=Optimizer.Sgd(lr=0.01, momentum=0.9),
        evaluate=Flow.Train.Evaluate(
          stage=EvalStage.AFTER_TRAIN,
          dataset_frac=0.2,
        ),
      ),
      batch_size=32,
    )
```

The `federate` staticmethod is mandatory.

## `FederateConfig` fields

| Field                                | Type                            | Default | Description |
|--------------------------------------|---------------------------------|---------|-------------|
| `flow`                               | `Flow.Train` or `Flow.Evaluate` | —       | Training flow. See below. |
| `batch_size`                         | `int`                           | `32`    | Mini-batch size. |
| `preprocess_cache`                   | `bool`                          | `False` | RL only: cache `preprocess()` output across iterations on agent disk. Safe only when the cached values depend on **frozen** weights. |
| `preprocess_context_size_limit_bytes`| `int`                           | 4 GiB   | Hard limit on the in-memory size of the context dataclass produced by `preprocess()`. Raises before the agent OOMs. |

## `Flow.Train` fields

| Field          | Type                         | Default | Description |
|----------------|------------------------------|---------|-------------|
| `optimizer`    | `Optimizer.*` or `None`      | `None`  | `None` selects FedSGD (gradient aggregation). |
| `local_epochs` | `int`                        | `1`     | Training passes per agent per round. Must be 1 for FedSGD. |
| `shuffle`      | `bool`                       | `True`  | Randomly permute train indices each epoch. |
| `evaluate`     | `Flow.Train.Evaluate` or `None` | `None`  | Evaluation config. `None` disables evaluation. |

## `Flow.Train.Evaluate` fields

| Field          | Type        | Default | Description |
|----------------|-------------|---------|-------------|
| `stage`        | `EvalStage` | —       | Which phases to run. Combine with `\|`: `BEFORE_TRAIN \| AFTER_TRAIN`. |
| `dataset_frac` | `float`    | —       | Fraction of records held out for the test split. Must be in `(0, 1)`. |

Both fields are required — no defaults.

### `EvalStage` flags

| Flag           | Value | When |
|----------------|-------|------|
| `BEFORE_TRAIN` | 1     | Before any SGD |
| `AFTER_EPOCH`  | 2     | After each epoch |
| `AFTER_TRAIN`  | 4     | After all epochs |

See [model — evaluation](model.md#evaluation) for the full lifecycle and `evaluate()` method contract.

## Optimizers

```python
Optimizer.Sgd(lr=0.01, momentum=0.0, weight_decay=0.0)
Optimizer.Adam(lr=0.001, beta1=0.9, beta2=0.999, weight_decay=0.0)
Optimizer.AdamW(lr=0.001, beta1=0.9, beta2=0.999, weight_decay=0.01)
```

All three accept `weight_decay`. `AdamW` decouples it (decoupled weight decay regularization, not added through gradient).

## Frozen-parameter detection (auto)

If your model freezes part of its parameters with `requires_grad_(False)` (typical RL pattern: a frozen reference policy), frozen parameters are automatically excluded from the federated state. Agents never upload frozen weights — the server only sees trainable parameters.

You don't need to configure this — the detection is automatic. Just freeze with `requires_grad_(False)` and the rest is handled. See [`examples/pytorch-dpo/plan.py`](../../../examples/pytorch-dpo/plan.py) for a full pattern.

## See also

- [Model](model.md) — declaring `federate()`.
- [RL recipes](rl-recipes.md) — when to use `preprocess_cache=True`.
- [GPU support](gpu.md) — combine with `require.gpu` in `task.yaml`.
- [task.yaml](../task-yaml.md) — task-level orthogonal config (iterations, datasets).
- Examples: [`examples/pytorch-adamw/`](../../../examples/pytorch-adamw/README.md), [`examples/pytorch-regression/`](../../../examples/pytorch-regression/README.md).
