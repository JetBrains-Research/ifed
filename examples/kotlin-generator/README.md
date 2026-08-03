# Kotlin Dataset Generator

[IFED](../../README.md) / [Examples](../../docs/examples/README.md) / Kotlin Dataset Generator

Demonstrates **generator virtual datasets** in the Kotlin engine — agents
produce synthetic data on-the-fly without needing any physical dataset.

## What This Demonstrates

- **Kotlin generator**: `SyntheticRecord.Companion.make()` produces records from scratch
- **No physical dataset**: `simulation.yaml` has no `datasets` section
- **Stopping condition**: returning `null` from `make()` signals end of generation
- **Counter/limit pattern**: state controls how many records are generated
- **Generator limit**: capped by `IFED_GENERATOR_LIMIT` env var (default: 10,000)

## How Kotlin Generators Work

Define a `data class` with a `companion object` containing a zero-argument
`make()` method that returns a nullable record:

```kotlin
data class SyntheticRecord(
  val x: Float,
  val label: Int
) {
  companion object {
    var counter = 0

    fun make(): SyntheticRecord? {
      if (counter >= 20) return null    // stop generating
      counter++
      val x = kotlin.random.Random.nextFloat()
      return SyntheticRecord(x = x, label = if (x > 0.5f) 1 else 0)
    }
  }
}
```

Key rules:
- `make()` takes **no arguments** (0 params = generator, 1 param = transformer)
- Return `null` to stop generation
- `var` fields in companion object persist across calls
- IFED calls `make()` repeatedly until `null`, then passes the sequence to `federate()`

## Generators vs Transformers (Kotlin)

| Aspect | Generator | Transformer |
|--------|-----------|-------------|
| `make()` signature | `fun make(): Record?` | `fun make(r: BaseRecord): Record?` |
| Parameters | 0 | 1 (base record) |
| Data source | Produces from scratch | Transforms existing dataset |
| Stopping | Returns `null` | Returns `null` to filter; stops at end of base |
| Physical dataset | Not required | Required (the base dataset) |

## Discovery

IFED discovers the generator by inspecting the companion object:
1. `federate()` takes `Sequence<SyntheticRecord>`
2. IFED finds `SyntheticRecord.Companion.make()`
3. `make()` has 0 value parameters → **generator**
4. At runtime, calls `make()` in a loop until `null`
5. Caps at `IFED_GENERATOR_LIMIT` (default: 10,000) records

## Running

```bash
ifed task play .
ifed task run . --server simulation
```

## See also

- [Kotlin virtual datasets](../../docs/tasks/kotlin/virtual-datasets.md) — generators.
- [Kotlin pitfalls](../../docs/tasks/kotlin/pitfalls.md) — shared companion state in simulation.
- [kotlin-transformer](../kotlin-transformer/) — transformer counterpart.
