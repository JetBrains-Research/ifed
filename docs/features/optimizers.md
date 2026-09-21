# Optimizers

[IFED](../../README.md) / [Docs](../README.md) / [Features](../../README.md#features) / Optimizers

Builder-based tasks select the agent optimizer through their strategy. Three are built in: `Sgd`, `Adam`, and `AdamW`.

## How to use

```python
plan = ifed.build_train(
    net=net, source=MyDataset, target="label", loss=ifed.Loss.cross_entropy,
    strategy=ifed.FedAvg(optimizer=ifed.Optimizer.AdamW(lr=0.001, weight_decay=0.01)),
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

[pytorch-builder](../../examples/pytorch-builder/README.md) — deeper Iris classifier using AdamW with weight decay and tuned hyperparameters.

## Reference

- [Federate config](../tasks/pytorch/federate-config.md) — full training-config reference.
- [`engine/pytorch/python/sdk/src/ifed/config.py`](../../engine/pytorch/python/sdk/src/ifed/config.py) — source of truth.

## See also

- [Multi-epoch local training](multi-epoch.md) — `local_epochs`.
- [Aggregation](aggregation.md) — what the server does after the optimizer.
