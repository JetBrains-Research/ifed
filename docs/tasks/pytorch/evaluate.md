# Evaluate an existing model

[IFED](../../../README.md) / [Docs](../../README.md) / [PyTorch](README.md) / Evaluation

Use `build_evaluate` to measure a fixed model on each agent's data and combine the scores. No optimizer or training loss is needed.

## Run a small evaluation

In a project with the [SDK installed](quickstart.md#install), save this as `evaluate.py` and run `uv run python evaluate.py`:

```python
import torch
from torch import nn
import ifed


class Iris(ifed.Dataset):
    sepal_length = ifed.Float()
    sepal_width = ifed.Float()
    petal_length = ifed.Float()
    petal_width = ifed.Float()
    species = ifed.Integer()


def accuracy(output: ifed.Output, target: ifed.Target) -> ifed.Scores:
    correct = (output.argmax(dim=1) == target.long()).float()
    return {"acc": float(correct.mean().item())}


net = nn.Sequential(nn.Linear(4, 16), nn.ReLU(), nn.Linear(16, 3))
plan = ifed.build_evaluate(
    net=net,
    source=Iris,
    target="species",
    evaluate=accuracy,
    metrics=ifed.Metrics().register(avg=["acc"]),
)
rows = Iris.from_columns(
    sepal_length=[5.1, 6.0, 6.3], sepal_width=[3.5, 2.2, 3.3],
    petal_length=[1.4, 4.0, 6.0], petal_width=[0.2, 1.0, 2.5],
    species=[0, 1, 2],
)
with ifed.submit(plan, ifed.LocalDatastore(datasets=[rows])) as task:
    state = task.result()
print("accuracy:", state.metrics.overall("acc"))
```

This checks the evaluation path with a randomly initialized network. The printed accuracy is between 0 and 1; it is not evidence of a trained model's quality.

## Load your weights

Before `build_evaluate(...)`, load weights into `net`:

```python
net.load_state_dict(torch.load("model.pt", weights_only=True))
```

The weights must match the network architecture. The original [quickstart](quickstart.md) saves weights for the network used above. For your own task, replace the network, schema and input data as needed.

Each agent evaluates exactly the weights supplied when the plan is built. Every row from the source is evaluated; there is no training holdout. Pass a plain evaluation function, not `ifed.Evaluate(...)`.

## Read the scores

`state.metrics` contains pooled scores. Unlike evaluation during training, names have no stage prefix, so use `overall("acc")`. The result has `params=None` and no automatic training `loss`.

`submit` runs one iteration by default. If you request more, each iteration evaluates the same model and replaces the preceding result; scores are not accumulated across iterations.

Next: use a [remote datastore](datasets.md#use-data-already-on-agents), or explore the [evaluation example](../../../examples/pytorch-evaluate/README.md) for built-in multiclass and binary metrics. Full API: [`build_evaluate`](reference/builders.md#build_evaluate).
