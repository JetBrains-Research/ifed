# Multi-epoch local training

[IFED](../../README.md) / [Docs](../README.md) / [Features](../../README.md#features) / Multi-epoch local training

By default each agent makes a single pass over its data per iteration (`local_epochs=1`). Increase it to let agents take more local steps before the server aggregates. Trades communication for compute.

## How to use

Set `local_epochs` in `FederateConfig`:

```python
@staticmethod
def federate() -> FederateConfig:
  return FederateConfig(
    flow=Flow.Train(
      optimizer=Optimizer.Sgd(lr=0.01),
      local_epochs=3,
    ),
  )
```

Higher values reduce the number of server rounds needed to converge but can amplify drift between agents (each agent runs longer in isolation before averaging). Tune with `batch_size` and the optimizer learning rate.

## Example

[pytorch-fedavg](../../examples/pytorch-fedavg/README.md) — `local_epochs=3` on the Iris classifier.

## Reference

- [Federate config](../tasks/pytorch/federate-config.md) — `local_epochs`, `batch_size`.

## See also

- [Optimizers](optimizers.md) — pair with the right learning rate.
- [Aggregation](aggregation.md) — what runs between local epochs.
