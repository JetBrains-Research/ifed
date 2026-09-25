# Multi-dataset

[IFED](../../README.md) / [Docs](../README.md) / [Features](../../README.md#features) / Multi-dataset

PyTorch plans can consume more than one dataset by giving a collection mapper or training `source()` a typed parameter per dataset. Each parameter is bound to the dataset named by its `Dataset` class, not by its position or its parameter name, so one class can fill only one parameter — annotating two parameters with the same class is a compile error. A mapper returns a summary; a training `source()` reconciles the datasets into tensors that the model and loss consume.

## How to use

### PyTorch

Type-annotate each mapper parameter with a `Dataset` subclass to summarize independent datasets:

```python
class Totals(NamedTuple):
  flowers: int
  sepal_length: float
  count: int


def summarize(iris: Iris, counts: Counts) -> Totals:
  return Totals(
    flowers=iris.len(),
    sepal_length=float(iris.sepal_length.tensor().double().sum().item()),
    count=int(counts.count.tensor().sum().item()),
  )


plan = ifed.build_collect(map=summarize, reduce=combine)
```

`combine()` adds the fields across agent contributions. Divide the combined sepal length by the combined flower count to get the global mean. `Iris` and `Counts` can have different lengths because they are summarized independently. See the runnable example below for the dataset declarations and reducer.

Training plans use the same typed binding in `source()`, which returns the tensors consumed by the model and loss.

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

- [pytorch-multi-dataset](../../examples/pytorch-multi-dataset/README.md) — independent Iris and Counts summaries using a two-dataset mapper.
- [kotlin-multi-dataset](../../examples/kotlin-multi-dataset/README.md) — multi-`Sequence<Record>` parameter on the Kotlin side.

## Reference

- [PyTorch datasets](../tasks/pytorch/datasets.md) — declaring `Dataset` subclasses.
- [Kotlin datasets](../tasks/kotlin/datasets.md) — the `<Name>Record` convention.
- [task.yaml](../tasks/task-yaml.md#datasets) — listing required datasets.

## See also

- [Transforming data in `source()`](../tasks/pytorch/virtual-datasets.md) — derive one dataset from another.
- [Reinforcement learning](reinforcement-learning.md) — `source()` also accepts multiple datasets.
