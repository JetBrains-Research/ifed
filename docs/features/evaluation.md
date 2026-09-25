# Evaluation

[IFED](../../README.md) / [Docs](../README.md) / [Features](../../README.md#features) / Evaluation

Measure a model on agent data and combine the scores across agents.

- **[Evaluate during training](../tasks/pytorch/metrics.md)** — reserve a random holdout and compare the model before training, after each local epoch, or after training.
- **[Evaluate an existing model](../tasks/pytorch/evaluate.md)** — measure fixed weights over all supplied rows without training.
- **[Runnable example](../../examples/pytorch-evaluate/README.md)** — multiclass accuracy, binary AUC and threshold selection.

For API details, see [evaluation stages](../tasks/pytorch/reference/custom-models.md#evalstage) and [metrics](../tasks/pytorch/reference/metrics.md).
