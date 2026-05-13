# Optimizers

[IFED](../../README.md) / [Docs](../README.md) / [Features](../../README.md#features) / Optimizers

PyTorch tasks pick an optimizer in their `federate()` config. Three are built in: `Sgd`, `Adam`, `AdamW`.

## How to use

Return one from `Model.federate()`:

```python
from ifed import FederateConfig, Flow, Optimizer

@staticmethod
def federate() -> FederateConfig:
  return FederateConfig(
    flow=Flow.Train(optimizer=Optimizer.AdamW(lr=0.001, weight_decay=0.01)),
  )
```

Constructors and defaults:

```python
Optimizer.Sgd(lr=0.01, momentum=0.0, weight_decay=0.0)
Optimizer.Adam(lr=0.001, beta1=0.9, beta2=0.999, weight_decay=0.0)
Optimizer.AdamW(lr=0.001, beta1=0.9, beta2=0.999, weight_decay=0.01)
```

All three accept `weight_decay`. `AdamW` decouples it (decoupled weight decay regularization), unlike `Adam` which adds it through the gradient.

## Example

[pytorch-adamw](../../examples/pytorch-adamw/README.md) — deeper Iris classifier using AdamW with weight decay and tuned hyperparameters.

## Reference

- [Federate config](../tasks/pytorch/federate-config.md) — full `FederateConfig` reference.
- [`engine/pytorch/common/src/main/resources/ifed.py`](../../engine/pytorch/common/src/main/resources/ifed.py) — source of truth.

## See also

- [Multi-epoch local training](multi-epoch.md) — `local_epochs`.
- [Aggregation](aggregation.md) — what the server does after the optimizer.
