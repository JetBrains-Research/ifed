# Virtual datasets

[IFED](../../README.md) / [Docs](../README.md) / [Features](../../README.md#features) / Virtual datasets

Deriving one dataset from another, filtering, or synthesizing records. In **PyTorch** this happens in the model's `source()` method; in **Kotlin** it is a `Dataset` subclass with a `make()` builder (transformer or generator).

## How to use

### PyTorch

All transformation happens in the model's `source()` method, which runs once per round over the agent's full data and returns the training `Dict[str, Tensor]`. Filter, derive features, join, or synthesize there:

```python
def source(self, iris: Iris) -> Dict[str, torch.Tensor]:
  keep = iris.sepal_length.tensor() >= 4.5         # filter
  feats = torch.stack([
    iris.sepal_length.tensor(), iris.sepal_width.tensor(),
    iris.petal_length.tensor(), iris.petal_width.tensor(),
  ], dim=1)
  return {"features": feats[keep], "label": iris.species.tensor()[keep]}
```

To train on synthetic data, drop the `Dataset` parameter and build the tensors directly. The returned dict's first dimension sets the record count:

```python
def source(self) -> Dict[str, torch.Tensor]:
  n = 50
  x = torch.randn(n, 4)
  label = (x.sum(dim=1) > 0).long()
  return {"features": x, "label": label}
```

See [transforming data in `source()`](../tasks/pytorch/virtual-datasets.md) for the full column API (joins, scaling, categorical encoding).

### Kotlin

A virtual dataset is a `Dataset` subclass with a `make()` builder. Two flavors: **transformers** read records from a base dataset and emit derived ones; **generators** synthesize records from scratch. Both can carry persistent state across calls. Returning `null` filters (transformer) or stops (generator). Total generated records are capped at `IFED_GENERATOR_LIMIT` (default `10000`) — set the env var on the agent to change it.

`companion object { fun make(...): XxxRecord? }` — transformer:

```kotlin
data class FeaturesRecord(val x: DoubleArray, val label: Int) {
  companion object {
    var accepted: Int = 0
    fun make(r: IrisRecord): FeaturesRecord? {
      if (r.sepalLength < 4.5) return null
      accepted += 1
      return FeaturesRecord(
        x = doubleArrayOf(r.sepalLength, r.sepalWidth, r.petalLength, r.petalWidth),
        label = r.species,
      )
    }
  }
}
```

Generator — `make()` with no parameters:

```kotlin
data class SyntheticRecord(val x: DoubleArray, val label: Int) {
  companion object {
    var counter: Int = 0
    fun make(): SyntheticRecord? {
      if (counter >= 50) return null
      counter += 1
      val x = DoubleArray(4) { Random.nextGaussian() }
      return SyntheticRecord(x = x, label = if (x.sum() > 0) 1 else 0)
    }
  }
}
```

## Examples

- Kotlin transformer: [kotlin-transformer](../../examples/kotlin-transformer/README.md).
- Kotlin generator: [kotlin-generator](../../examples/kotlin-generator/README.md).

## Reference

- [Transforming data in `source()` (PyTorch)](../tasks/pytorch/virtual-datasets.md) — feature engineering, filtering, joins, synthesis.
- [Virtual datasets (Kotlin)](../tasks/kotlin/virtual-datasets.md) — `make()` builders.

## See also

- [Multi-dataset](multi-dataset.md) — combine multiple datasets in `source()`.
- [Dataset slicing](dataset-slicing.md) — to limit a transformer, slice its base.
- [Reinforcement learning](reinforcement-learning.md) — build per-record auxiliary tensors in `source()`.
