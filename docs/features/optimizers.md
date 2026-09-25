# Optimizers

[IFED](../../README.md) / [Docs](../README.md) / [Features](../../README.md#features) / Optimizers

PyTorch tasks support SGD, Adam and AdamW for local training. Select the optimizer through `FedAvg(optimizer=...)`.

- [Training options](../tasks/pytorch/federate-config.md#optimizers) — choose an optimizer and understand when its state resets.
- [Optimizer reference](../tasks/pytorch/reference/custom-models.md#optimizer) — arguments and defaults.
- [Training example](../../examples/pytorch-builder/README.md) — compare the three optimizers on the same task.
