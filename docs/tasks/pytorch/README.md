# PyTorch plans

[IFED](../../../README.md) / [Docs](../../README.md) / [Tasks](../README.md) / PyTorch

A PyTorch plan is `plan.py` containing exactly one `nn.Module` subclass plus server-side callbacks. Agent-side training runs in a C++ libtorch sandbox; server-side callbacks run in embedded CPython on the executor.

## Reading order

1. [Model](model.md) — the `nn.Module`, signature-driven binding, `loss()` method, TorchScript constraints.
2. [Datasets](datasets.md) — `Dataset` subclasses, `field()`, `Iris.Record` NamedTuple.
3. [Virtual datasets](virtual-datasets.md) — transformers and generators with `make()`.
4. [Federate config](federate-config.md) — optimizers, batch size, local epochs.
5. [Server callbacks](server-callbacks.md) — `init`, `prepare`, `aggregate`, `finalize`.
6. [GPU support](gpu.md) — `require.gpu`, CUDA, MPS.
7. [RL recipes](rl-recipes.md) — PPO, DPO, DRPO with `preprocess()` and a typed context dataclass.
8. [Pitfalls](pitfalls.md) — TorchScript flat layers, name shadowing, batch alignment.

## See also

- [Concepts](../../concepts.md) — federated lifecycle.
- [Examples](../../examples/README.md) — runnable PyTorch plans.
- [Troubleshooting](../troubleshooting.md) — error categories and remediation.
