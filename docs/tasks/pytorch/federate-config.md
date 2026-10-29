# Adjust training options

[IFED](../../../README.md) / [Docs](../../README.md) / [PyTorch](README.md) / Training options

Choose how much work each agent does and how its updates are combined. In the [quickstart's `build()`](quickstart.md), replace the strategy and batch size arguments with:

```python
strategy=ifed.FedAvg(
    optimizer=ifed.Optimizer.Adam(lr=0.001),
    local_epochs=2,
),
batch_size=64,
```

These are arguments inside `ifed.build_train(...)`, not a standalone script.

## Iterations, epochs and batches

| Setting | Meaning | Default |
|---|---|---|
| `submit(..., iterations=5)` | Five cycles of agent training and aggregation | 1; the scaffold requests 3 |
| `FedAvg(local_epochs=2)` | Two passes through each agent's training rows per iteration | 1 |
| `build_train(batch_size=64)` | Up to 64 rows per training step | 32 |
| `build_train(shuffle=True)` | Shuffle training rows each epoch | `True` |

For example, five iterations with two local epochs perform ten local training passes along the way, with aggregation after every two passes. Remote iterations can use different agents, so this does not guarantee ten passes over every agent's data.

A smaller batch uses less memory. `batch_size=None` processes all local training rows in one batch. More local epochs do more work between exchanges with the server; try small changes and compare evaluation metrics.

## Optimizers

Choose one of these expressions as the `optimizer=` argument:

```python
ifed.Optimizer.Sgd(lr=0.01, momentum=0.9)
ifed.Optimizer.Adam(lr=0.001)
ifed.Optimizer.AdamW(lr=0.001, weight_decay=0.01)
```

Optimizer state, such as momentum and Adam's running moments, resets at each iteration. It persists across batches and local epochs within that iteration. The model weights continue from the preceding iteration.

See the [optimizer reference](reference/custom-models.md#optimizer) for all options.

## Aggregation

`FedAvg` averages trained weights, weighting each agent by its input record count (`n`). Use `FedAvg(weighted=False)` to give each contributing agent equal weight.

For server-side gradient updates, use `strategy=ifed.FedSgd(lr=0.01)`. Each agent returns its mean training gradient and the server takes one SGD step per iteration. It uses one local epoch and weights agents equally by default; `weighted=True` weights by rows actually trained on, after preprocessing and holdout.

Both strategies skip unusable contributions, including their metrics. By default, an iteration fails if more than half its contributions must be skipped, or none remain. `max_skipped_share=0.0` makes any skipped contribution fail the iteration. See the [strategy reference](reference/builders.md) for custom strategies and validation rules.

## Evaluation

Add `evaluate=ifed.Evaluate(...)` to `build_train` to reserve rows for evaluation. The [metrics guide](metrics.md) shows the function, registration and result access together.

For evaluation without training, use [`build_evaluate`](evaluate.md).
