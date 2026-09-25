# PyTorch

[IFED](../../../README.md) / [Docs](../../README.md) / [Tasks](../README.md) / PyTorch

Use ordinary PyTorch networks and Python functions to work with distributed data. Build a plan, run it with `ifed.submit()`, and read the result in Python.

**[Start here: train a model locally →](quickstart.md)**

The quickstart uses sample data on your computer. You can run it without an account or a server.

## What do you want to do?

| Goal | Start with | Runnable example |
|---|---|---|
| Train a model | [Quickstart](quickstart.md) · `build_train` | [Training and preprocessing](../../../examples/pytorch-builder/README.md) |
| Evaluate a model | [Evaluation guide](evaluate.md) | [Evaluation](../../../examples/pytorch-evaluate/README.md) |
| Collect statistics | [Collection guide](collect.md) | [Collection](../../../examples/pytorch-collect/README.md) |
| Control each iteration | [Sessions](sessions.md) | [Client optimization](../../../examples/pytorch-client-optimizer/README.md) |
| Work in a notebook | [Notebook example](../../../examples/pytorch-notebook/README.md) | [Training notebook](../../../examples/pytorch-notebook/iris.ipynb) |

## Go further

- [Train your own model](model.md) — network inputs and loss.
- [Supply data](datasets.md) and [prepare inputs](virtual-datasets.md) — rows, files and transformations.
- [Training options](federate-config.md) and [metrics](metrics.md) — tune and evaluate your task.
- [Run remotely](running.md) — authentication, progress, saved results and attachment.
- [Sessions and notebooks](sessions.md) — control each iteration.
- [Text](text.md), [existing weights](external-weights.md), [devices](gpu.md) and [dependencies](dependencies.md) — focused guides.
- [More examples](../../examples/README.md#pytorch) — text, multiple datasets and shared Python packages.
- [Advanced model authoring](custom-models.md) and [server callbacks](server-callbacks.md) — customize how a task computes and combines contributions.
- [SDK reference](sdk-reference.md) — look up API contracts as you need them.
