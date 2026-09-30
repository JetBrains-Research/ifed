# Prepare your data

[IFED](../../../README.md) / [Docs](../../README.md) / [PyTorch](README.md) / Preprocessing

A source function turns an agent's datasets into the tensors your network needs. Use it when the dataset shortcut cannot express your feature selection or preprocessing.

The snippets below extend the original [quickstart `plan.py`](quickstart.md), whose network is an `nn.Sequential` with four inputs.

## Filter and select features

Add this function above `build()`:

```python
def source(iris: Iris) -> ifed.Rows:
    kept = iris.filter(iris.petal_width.tensor() > 0)
    features = torch.stack([
        kept.sepal_length.tensor(), kept.sepal_width.tensor(),
        kept.petal_length.tensor(), kept.petal_width.tensor(),
    ], dim=1)
    return {"input": features, "species": kept.species.tensor()}
```

Change `source=Iris` to `source=source` in `build()`. Keep `target="species"`.

The source returns `"input"` because `nn.Sequential.forward()` takes an argument named `input`. If your network instead defines `forward(self, features)`, return `"features"`.

`iris.petal_width` is a column; `.tensor()` reads its values. `filter()` applies one mask to every column, so the labels stay aligned with the features. All returned tensors must have the same first dimension: the number of remaining rows.

## Reuse preprocessing settings

Use `ifed.Source` when preprocessing has configuration or state. This version scales each input by a fixed factor:

```python
class ScaledIris(ifed.Source):
    def __init__(self, scale: float):
        super().__init__()
        self.scale = scale

    def forward(self, iris: Iris) -> ifed.Rows:
        features = torch.stack([
            iris.sepal_length.tensor(), iris.sepal_width.tensor(),
            iris.petal_length.tensor(), iris.petal_width.tensor(),
        ], dim=1)
        return {"input": features / self.scale, "species": iris.species.tensor()}
```

Pass `source=ScaledIris(10.0)` in `build()`. Source settings travel with the task, and source parameters are not trained. For text and vocabulary state, see the [tokenization example](../../../examples/pytorch-text-session/README.md).

## Combine datasets explicitly

A source can accept several dataset-typed arguments. Each dataset arrives with its own rows and order; equal row counts do not guarantee alignment. Join by a shared key when rows describe the same entities. The [dataset reference](reference/datasets.md#dataset) documents `join()` and `join_on()`; the [multi-dataset example](../../../examples/pytorch-multi-dataset/README.md) shows how to provide several datasets per agent.

## Execution constraints

- Preprocessing runs once per agent per iteration, before batching, without gradient tracking. It sees that agent's full input dataset.
- Dataset tensors and source preprocessing run on CPU, including registered buffers and frozen layers. Network batches move to the selected device afterward; see [devices](gpu.md#preprocessing-stays-on-cpu).
- Source functions must support TorchScript and IFED's [column operations](reference/columns.md). Load files or construct Python resources before building the plan.

There is no separate dataset declaration for the tensors returned by your source. Dataset requirements refer to the input datasets, such as `Iris`.

Next: [add evaluation](metrics.md) or explore the [training and feature-engineering example](../../../examples/pytorch-builder/README.md).
