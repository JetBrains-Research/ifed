# PyTorch

[IFED](../../../README.md) / [Docs](../../README.md) / [Tasks](../README.md) / PyTorch

Use ordinary PyTorch networks and Python functions to work with distributed data. Build a plan, run it with `ifed.submit()`, and read the result in Python.

**[Start here: train a model locally →](quickstart.md)**

The quickstart uses sample data on your computer. You can run it without an account or a server.

## What do you want to do?

| Goal | Start with | Runnable example |
|---|---|---|
| Train a model | [Quickstart](quickstart.md) · `build_train` | [Training and preprocessing](../../../examples/pytorch-builder/README.md) |
| Evaluate a model | [`build_evaluate`](sdk-reference.md#build_evaluate) | [Evaluation](../../../examples/pytorch-evaluate/README.md) |
| Collect statistics | [`build_collect`](sdk-reference.md#build_collect) | [Collection](../../../examples/pytorch-collect/README.md) |
| Control each iteration | [Sessions and results](../viewing-results.md#pytorch-save-results-in-your-script) | [Client optimization](../../../examples/pytorch-client-optimizer/README.md) |
| Work in a notebook | [Notebook example](../../../examples/pytorch-notebook/README.md) | [Training notebook](../../../examples/pytorch-notebook/iris.ipynb) |

## Go further

- [Builder reference](sdk-reference.md#plan-builders) — training, evaluation and collection options.
- [Read and save results](../viewing-results.md#pytorch-save-results-in-your-script) — model weights, metrics and attachment.
- [More examples](../../examples/README.md#pytorch) — text, multiple datasets and shared Python packages.
- [Advanced model authoring](model.md) and [server callbacks](server-callbacks.md) — customize how a task computes and combines contributions.
- [SDK reference](sdk-reference.md) — look up API contracts as you need them.
