# Optimizers

[IFED](../../README.md) / [Docs](../README.md) / [Features](../../README.md#features) / Optimizers

PyTorch tasks use vanilla SGD for local (agent-side) training. Adaptive optimizers like Adam lose their state between iterations in federated learning, so they belong on the server side instead.

## How to use

Return `Optimizer.Sgd` from `Model.federate()`:

```python
from ifed import FederateConfig, Flow, Optimizer

@staticmethod
def federate() -> FederateConfig:
  return FederateConfig(
    flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01)),
  )
```

Constructor and defaults:

```python
Optimizer.Sgd(lr=0.01, weight_decay=0.0)
```

Setting `optimizer=None` enables FedSGD (gradient-only mode, requires `local_epochs=1`).

## Server-side adaptive optimization

For adaptive learning rates, apply the optimizer server-side during `finalize()`. The server persists across iterations, so optimizer state (momentum, variance estimates) is never lost. See [pytorch-fedavg](../../examples/pytorch-fedavg/README.md) for a complete FedAdam example.

## Reference

- [Federate config](../tasks/pytorch/federate-config.md) — full `FederateConfig` reference.
- [`engine/pytorch/common/src/main/resources/ifed.py`](../../engine/pytorch/common/src/main/resources/ifed.py) — source of truth.

## See also

- [Multi-epoch local training](multi-epoch.md) — `local_epochs`.
- [Aggregation](aggregation.md) — what the server does after the optimizer.
