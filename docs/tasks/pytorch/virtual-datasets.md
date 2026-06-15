# Transforming data in `source()`

[IFED](../../../README.md) / [Docs](../../README.md) / [Tasks](../README.md) / [PyTorch](README.md) / Transforming data

All per-agent data transformation happens in the model's `source()` method: feature engineering, filtering, joins, scaling, categorical encoding, and synthetic-record generation. `source()` runs once per round over the agent's full local data and returns the `Dict[str, Tensor]` the model trains on.

## Transforming

Read raw columns, derive features, filter rows, and return the training dict. `source()` runs under `no_grad` in `eval()` mode, so you may even use the current model weights to derive auxiliary tensors.

```python
class Features(FederatedModel):
  def __init__(self):
    super().__init__(flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01)), batch_size=32)
    self.fc = nn.Linear(4, 3)

  def source(self, iris: Iris) -> Dict[str, torch.Tensor]:
    # filter: keep only rows with sepal_length >= 4.5
    keep = iris.sepal_length.tensor() >= 4.5
    feats = torch.stack([
      iris.sepal_length.tensor(), iris.sepal_width.tensor(),
      iris.petal_length.tensor(), iris.petal_width.tensor(),
    ], dim=1)
    return {"features": feats[keep], "label": iris.species.tensor()[keep]}
```

Equivalent row-wise filtering with `data.filter(mask)` keeps every column aligned:

```python
def source(self, iris: Iris) -> Dict[str, torch.Tensor]:
  kept = iris.filter(iris.sepal_length.tensor() >= 4.5)
  return {"features": kept.floats().tensors(), "label": kept.get_integer("species").tensor()}
```

See [datasets](datasets.md#column-methods) for the full column API (`robust_scale`, `to_categorical`, `is_null`, `percentile`, joins, …).

## Generating

To train on synthetic data, drop the `Dataset` parameter and build the tensors in `source()` directly — the analog of a no-argument Kotlin generator. The record count is whatever first dimension you produce:

```python
def source(self) -> Dict[str, torch.Tensor]:
  n = 50
  x = torch.randn(n, 4)
  label = (x.sum(dim=1) > 0).long()
  return {"features": x, "label": label}
```

## Joining multiple datasets

`source()` can take several datasets, but they arrive independently — IFED does not pair their rows. You combine them yourself, normally with a key join:

```python
def source(self, events: Events, labels: Labels) -> Dict[str, torch.Tensor]:
  merged = events.join(labels, on="request_id", how="inner")
  return {"features": merged.floats().tensors(), "target": merged.get_boolean("clicked").tensor().float()}
```

A join pairs rows explicitly on the key. Index-wise combination (slicing both to the same length) is only safe when you can guarantee `events[i]` already corresponds to `labels[i]` — see [pitfalls](pitfalls.md#multi-dataset-alignment).

## Constraints

`source()` is compiled to TorchScript (extended with IFED column ops), so the same constraints as `forward()`/`loss()` apply: tensor ops only, no Python distributions, no helper imports. See [pitfalls](pitfalls.md) and [model — TorchScript constraints](model.md#torchscript-constraints).

## Wiring into `task.yaml`

Declare the **physical** dataset(s) your `source()` consumes in `task.yaml`. There is no separate declaration for derived data — it only exists inside `source()` on the agent.

`slice` in `task.yaml` truncates a physical dataset to its first N records before `source()` runs.

## See also

- [Datasets](datasets.md) — column descriptors and the full `source()` column API.
- [Model](model.md) — where `source()` fits in the agent training loop.
- [RL recipes](rl-recipes.md) — building per-record auxiliary tensors in `source()`.
- [Pitfalls](pitfalls.md) — multi-dataset alignment, TorchScript gotchas.
- [task.yaml](../task-yaml.md#datasets) — `datasets:` requirements and `slice`.
