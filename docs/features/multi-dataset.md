# Multi-dataset

[IFED](../../README.md) / [Docs](../README.md) / [Features](../../README.md#features) / Multi-dataset

Models can consume more than one dataset by giving `source()` a typed parameter per dataset. Each parameter is bound to the dataset named by its `Dataset` class, not by its position or its parameter name, so one class can fill only one parameter — annotating two parameters with the same class is a compile error. `source()` reconciles the datasets into a single `Dict[str, Tensor]` that `forward()` / `loss()` then consume.

## How to use

### PyTorch

Type-annotate each `source()` parameter with a `Dataset` subclass and combine them:

```python
class MultiInputModel(FederatedModel):
  def source(self, iris: Iris, counts: Counts) -> Dict[str, torch.Tensor]:
    features = torch.stack([
      iris.sepal_length.tensor(), iris.sepal_width.tensor(),
      iris.petal_length.tensor(), iris.petal_width.tensor(),
    ], dim=1)
    return {
      "features": features,
      "label": iris.species.tensor(),
      "weight": counts.get_integer("count").tensor().float(),
    }

  def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    return self.fc2(torch.relu(self.fc1(data["features"])))

  def loss(self, output, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    ce = F.cross_entropy(output, data["label"].long(), reduction='none')
    return (ce * data["weight"]).mean()
```

### Kotlin

`federate()` takes one `Sequence<XxxRecord>` per dataset:

```kotlin
fun federate(
  state: AgentState,
  irises: Sequence<IrisRecord>,
  counts: Sequence<CountsRecord>,
): AgentState {
  val pairs = irises.zip(counts)
  return AgentState(weighted = pairs.sumOf { (i, s) -> i.score * s.count.toDouble() })
}
```

The datasets arrive independently — IFED does not pair their rows. Combine them inside `source()`, normally with a key join (`iris.join(counts, on="id", how="inner")`); index-wise combination is only safe if you can guarantee `iris[i]` already corresponds to `counts[i]`.

## Examples

- [pytorch-multi-dataset](../../examples/pytorch-multi-dataset/README.md) — Iris features for the model, `Counts.count` as a per-sample loss weight.
- [kotlin-multi-dataset](../../examples/kotlin-multi-dataset/README.md) — multi-`Sequence<Record>` parameter on the Kotlin side.

## Reference

- [PyTorch datasets](../tasks/pytorch/datasets.md) — declaring `Dataset` subclasses.
- [Kotlin datasets](../tasks/kotlin/datasets.md) — the `<Name>Record` convention.
- [task.yaml](../tasks/task-yaml.md#datasets) — listing required datasets.

## See also

- [Transforming data in `source()`](../tasks/pytorch/virtual-datasets.md) — derive one dataset from another.
- [Reinforcement learning](reinforcement-learning.md) — `source()` also accepts multiple datasets.
