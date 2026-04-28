# Federate config

[IFED](../../../README.md) / [Docs](../../README.md) / [Tasks](../README.md) / [PyTorch](README.md) / Federate config

`FederateConfig` declares per-task training hyperparameters. It is returned from `Model.federate()`:

```python
from ifed import FederateConfig, Optimizer

class IrisClassifier(nn.Module):
  ...

  @staticmethod
  def federate() -> FederateConfig:
    return FederateConfig(
      optimizer=Optimizer.Sgd(lr=0.01, momentum=0.9),
      local_epochs=1,
      batch_size=32,
    )
```

The `federate` staticmethod is mandatory.

## Fields

| Field                                | Type             | Default | Description                                                       |
|--------------------------------------|------------------|---------|-------------------------------------------------------------------|
| `optimizer`                          | `Optimizer.*`    | —       | One of `Optimizer.Sgd`, `Optimizer.Adam`, `Optimizer.AdamW`.      |
| `local_epochs`                       | `int`            | `1`     | Training passes per agent per round.                              |
| `batch_size`                         | `int`            | `32`    | Mini-batch size.                                                  |
| `preprocess_cache`                   | `bool`           | `False` | RL only: cache `preprocess()` output across iterations on agent disk. Safe only when the cached values depend on **frozen** weights. |
| `preprocess_context_size_limit_bytes`| `int`            | 4 GiB   | Hard limit on the in-memory size of the context dataclass produced by `preprocess()`. Raises before the agent OOMs. |

## Optimizers

```python
Optimizer.Sgd(lr=0.01, momentum=0.0, weight_decay=0.0)
Optimizer.Adam(lr=0.001, beta1=0.9, beta2=0.999, weight_decay=0.0)
Optimizer.AdamW(lr=0.001, beta1=0.9, beta2=0.999, weight_decay=0.01)
```

All three accept `weight_decay`. `AdamW` decouples it (decoupled weight decay regularization, not added through gradient).

## Frozen-parameter detection (auto)

If your model freezes part of its parameters with `requires_grad_(False)` (typical RL pattern: a frozen reference policy), the compiler scans `model.named_parameters()` and emits `exclude_param_prefixes` in the compiled config. The C++ training loop then drops those keys from the `AgentState` saved at the end of `federate()`. Result: agents never upload frozen weights — the server only sees trainable parameters.

You don't need to configure this — the detection is automatic. Just freeze with `requires_grad_(False)` and the rest is handled. See [`examples/pytorch-dpo/plan.py`](../../../examples/pytorch-dpo/plan.py) for a full pattern.

## See also

- [Model](model.md) — declaring `federate()`.
- [RL recipes](rl-recipes.md) — when to use `preprocess_cache=True`.
- [GPU support](gpu.md) — combine with `require.gpu` in `task.yaml`.
- [task.yaml](../task-yaml.md) — task-level orthogonal config (iterations, datasets).
- Examples: [`examples/pytorch-adamw/`](../../../examples/pytorch-adamw/README.md), [`examples/pytorch-regression/`](../../../examples/pytorch-regression/README.md).
