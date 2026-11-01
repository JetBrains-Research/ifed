# Train your first model

[IFED](../../../README.md) / [Docs](../../README.md) / [PyTorch](README.md) / Quickstart

Run a small classifier locally, inspect its training metrics, and save the model weights. You need no account or running server.

> This guide targets SDK 6.0.4, which is not yet published. For this checkout, complete the [local SDK setup](../../dev/pytorch-local-sdk.md) first, then continue at **Create and run** below.

## Install

Install [uv](https://docs.astral.sh/uv/getting-started/installation/) and the IFED CLI:

```bash
curl -fsSL https://raw.githubusercontent.com/JetBrains-Research/ifed/main/tool/install.sh | sh
```

While the repository is private, use the [authenticated install steps](../../cli/upgrade.md#install).

The generated project uses Python 3.10–3.13. `uv` prepares its Python environment and dependencies.

## Create and run

```bash
ifed task pytorch my_task
cd my_task
uv run python plan.py
```

The script trains a network with four inputs and three output classes. It runs three iterations with one local agent using 30 generated rows with the Iris column names.

Each iteration trains a copy of the model on each agent's data, then averages the updated weights. This first run does everything in your Python process.

The script prints a metrics bundle containing `n` and `loss`, followed by:

```text
Saved model.pt
```

`n` is the number of input records in the last iteration (30 here); `loss` is the average training loss. These randomly generated features and labels check that the task runs; they do not measure useful classification accuracy.

## Understand the plan

Open `plan.py`. The `Iris` class declares the data columns:

```python
class Iris(ifed.Dataset):
    sepal_length = ifed.Float()
    sepal_width = ifed.Float()
    petal_length = ifed.Float()
    petal_width = ifed.Float()
    species = ifed.Integer()
```

The file imports `ifed`, `torch` and `nn` from `torch`. Its `build()` function connects the dataset to an ordinary PyTorch network:

```python
def build() -> ifed.Plan:
    return ifed.build_train(
        net=nn.Sequential(nn.Linear(4, 16), nn.ReLU(), nn.Linear(16, 3)),
        source=Iris,
        target="species",
        loss=ifed.Loss.cross_entropy,
        strategy=ifed.FedAvg(optimizer=ifed.Optimizer.Sgd(lr=0.01, momentum=0.9)),
        batch_size=32,
    )
```

With this dataset shortcut, the four non-target columns become the network inputs in declaration order. `species` supplies the class labels. `FedAvg` averages the agents' trained weights, weighted by their input record counts.

`datastore(args)` supplies the data. For the local run it creates sample rows and puts them in a `LocalDatastore`; the network and plan stay independent of where the data comes from.

## Use the result

The script's `main()` submits the plan and waits for the result. These are its essential calls, using the `store` and `args` it has already created:

```python
with ifed.submit(build(), store, **args.ifed.submit) as task:
    state = task.result()
    torch.save(state.params, "model.pt")
    print(state.metrics)
```

`state.params` contains the trained weights. To load them into the same network, save the following as `predict.py` next to `plan.py`, then run `uv run python predict.py`:

```python
import torch
from torch import nn

net = nn.Sequential(nn.Linear(4, 16), nn.ReLU(), nn.Linear(16, 3))
net.load_state_dict(torch.load("model.pt", weights_only=True))
net.eval()
with torch.no_grad():
    prediction = net(torch.tensor([[5.1, 3.5, 1.4, 0.2]])).argmax(dim=1)
print("Predicted class:", prediction.item())
```

The predicted class is 0, 1 or 2. It is only a check that the saved weights can be used; training on real labeled data comes next.

## Try a change

Run five iterations instead of three:

```bash
uv run python plan.py --iterations 5
```

Or change the learning rate in `build()` and run again. Each invocation starts a new training task and replaces `model.pt`. Run `uv run python plan.py --help` to see the script's options.

Next, [supply your own data](datasets.md), [adapt the network](model.md), or [add evaluation](metrics.md). The [training example](../../../examples/pytorch-builder/README.md) combines these features with real Iris data.
