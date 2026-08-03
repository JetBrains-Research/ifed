# Virtual datasets

[IFED](../../../README.md) / [Docs](../../README.md) / [Tasks](../README.md) / [Kotlin](README.md) / Virtual datasets

A virtual dataset is a record data class with a `companion object` that contains a `make()` function. Two flavors:

- **Transformer** — `make(record: SourceRecord)` reads a base dataset record by record and emits a derived one.
- **Generator** — `make()` (no args) produces records from scratch.

In both cases, returning `null` filters / stops emission.

## Transformer

```kotlin
data class TransformedRecord(val feature: Double, val label: Int) {
  companion object {
    var accepted = 0    // state persists across make() calls

    fun make(record: CountsRecord): TransformedRecord? {
      if (record.count < 0) return null   // filter
      accepted++
      return TransformedRecord(feature = record.count * 2.0, label = record.count)
    }
  }
}
```

The IFED runtime introspects the companion object and finds the `make` function with the right shape. The dataset name (`Transformed`) follows the same `<Name>Record` rule.

See [`examples/kotlin-transformer/`](../../../examples/kotlin-transformer/README.md).

## Generator

```kotlin
data class SyntheticRecord(val x: Float) {
  companion object {
    var counter = 0

    fun make(): SyntheticRecord? {
      if (counter >= 100) return null   // stop generating
      counter++
      return SyntheticRecord(x = kotlin.random.Random.nextFloat())
    }
  }
}
```

See [`examples/kotlin-generator/`](../../../examples/kotlin-generator/README.md).

### Generator hard limit

Total generated records are capped at `IFED_GENERATOR_LIMIT` (default `10000`). Set the env var on the agent to change the cap:

```bash
IFED_GENERATOR_LIMIT=100000 ifed agent ./store --server http://localhost:8080
```

## Companion state

Companion-object `var` fields persist across `make()` calls within one agent's federate round. They are **not** sent back to the server — they live only in the builder's lifetime. Use them for counters, accumulators, RNG state, etc.

```kotlin
companion object {
  var accepted = 0
  var rejected = 0
  fun make(r: CountsRecord): TransformedRecord? {
    if (r.count < 0) { rejected++; return null }
    accepted++
    return TransformedRecord(feature = r.count.toDouble(), label = r.count)
  }
}
```

## Slicing

`slice` in `task.yaml` truncates physical datasets only. To limit a transformer's input, slice its base. To limit a generator, return `null` from `make()`.

## See also

- [Plan](plan.md) — `federate()` consumes virtual datasets the same way as physical ones.
- [Datasets](datasets.md) — base record classes.
- [Pitfalls](pitfalls.md) — shared state visibility, version pinning.
- Examples: [`examples/kotlin-transformer/`](../../../examples/kotlin-transformer/README.md), [`examples/kotlin-generator/`](../../../examples/kotlin-generator/README.md).
