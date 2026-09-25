# Multi-epoch local training

[IFED](../../README.md) / [Docs](../README.md) / [Features](../../README.md#features) / Multi-epoch local training

Agents make one pass over their training rows per iteration by default. Set `local_epochs` on `FedAvg` to do more work between aggregations.

[Training options](../tasks/pytorch/federate-config.md#iterations-epochs-and-batches) explains epochs, iterations and batches together. More local work can reduce communication, but can also make agent updates diverge; compare evaluation metrics as you tune it.

See the [training example](../../examples/pytorch-builder/README.md) for two local epochs with preprocessing and evaluation.
