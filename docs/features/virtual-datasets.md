# Virtual datasets

[IFED](../../README.md) / [Docs](../README.md) / [Features](../../README.md#features) / Virtual datasets

A virtual dataset is a `Dataset` subclass with a `make()` method that produces records on the fly. Two flavors: **transformers** read records from a base dataset and emit derived ones; **generators** synthesize records from scratch. Both can carry persistent state across calls.

## How to use

Returning `None` filters (transformer) or stops (generator). Total generated records are capped at `IFED_GENERATOR_LIMIT` (default `10000`) — set the env var on the agent to change it.

### PyTorch

Transformer — `make(self, r: Source.Record)`:

```python
class Features(Dataset):
  features = field(float, size=4)
  label = field(int)

  accepted = state(int)   # persists across make() calls

  def make(self, r: "Iris.Record") -> "Optional[Features.Record]":
    if r.sepal_length.item() < 4.5:
      return None    # filter this record out
    self.accepted += 1
    return Features.Record(
      features=torch.stack([r.sepal_length, r.sepal_width, r.petal_length, r.petal_width]),
      label=r.species,
    )
```

Generator — `make(self)`:

```python
class Synthetic(Dataset):
  x = field(float, size=4)
  label = field(int)
  counter = state(int)

  def make(self) -> "Optional[Synthetic.Record]":
    if self.counter >= 50:
      return None
    self.counter += 1
    x = torch.randn(4)
    return Synthetic.Record(x=x, label=torch.tensor(1 if x.sum().item() > 0 else 0))
```

### Kotlin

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

- PyTorch transformer: [pytorch-transformer](../../examples/pytorch-transformer/README.md).
- PyTorch generator: [pytorch-generator](../../examples/pytorch-generator/README.md).
- Kotlin transformer: [kotlin-transformer](../../examples/kotlin-transformer/README.md).
- Kotlin generator: [kotlin-generator](../../examples/kotlin-generator/README.md).

## Reference

- [Virtual datasets (PyTorch)](../tasks/pytorch/virtual-datasets.md) — full reference, builder compilation.
- [Virtual datasets (Kotlin)](../tasks/kotlin/virtual-datasets.md) — Kotlin equivalent.

## See also

- [Multi-dataset](multi-dataset.md) — virtual datasets compose with multiple typed parameters.
- [Dataset slicing](dataset-slicing.md) — to limit a transformer, slice its base.
- [Reinforcement learning](reinforcement-learning.md) — generators are common for replay buffers.
