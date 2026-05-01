# Kotlin Dataset Transformer

[IFED](../../README.md) / [Examples](../../docs/examples/README.md) / Kotlin Dataset Transformer

Demonstrates **virtual dataset transformers** in the Kotlin engine: a
`companion object` with a `make()` method that transforms raw SelfTest records
into a derived dataset, with record filtering and persistent state.

## What This Demonstrates

- **Kotlin transformer**: `ScaledRecord.Companion.make(record: SelfTestRecord)` builds derived records
- **Record filtering**: returning `null` from `make()` excludes the record
- **State persistence**: the `accepted` counter persists across `make()` calls
- **Auto-discovery**: IFED finds the transformer by inspecting the `companion object`

## How Kotlin Transformers Work

Define a `data class` with a `companion object` containing a `make()` method
that takes a base record and returns a nullable derived record:

```kotlin
data class ScaledRecord(
  val value: Double,
  val weight: Int
) {
  companion object {
    var accepted = 0    // state persists across calls

    fun make(record: SelfTestRecord): ScaledRecord? {
      if (record.count <= 0) return null    // filter
      accepted++
      return ScaledRecord(
        value = record.count * 2.5,
        weight = accepted,
      )
    }
  }
}
```

Key rules:
- `make()` takes **one parameter** of the base record type
- Return `null` to filter out a record
- Companion object `var` fields persist across calls (reset per iteration)
- The `federate()` function receives `Sequence<ScaledRecord>` — the transformed data
- IFED auto-discovers the transformer via reflection on `companion object`

## How It's Discovered

When `federate()` takes a `Sequence<ScaledRecord>` parameter, IFED:
1. Looks for `ScaledRecord.Companion.make()` via reflection
2. Finds `make(record: SelfTestRecord)` → this is a **transformer** (1 parameter = transformer, 0 = generator)
3. Identifies `SelfTestRecord` as the **base dataset** (name: "SelfTest")
4. At runtime, iterates over the SelfTest dataset, calling `make()` for each record
5. Passes the resulting `Sequence<ScaledRecord>` to `federate()`

## Kotlin Transformers vs PyTorch Transformers

| Aspect | Kotlin | PyTorch |
|--------|--------|---------|
| Definition | `companion object { fun make() }` | `def make(self)` on `Dataset` subclass |
| State | `var` in companion object | `state()` descriptor on `Dataset` |
| Filtering | Return `null` | Return `None` |
| Construction | `ScaledRecord(...)` | `Dataset.Record(...)` |
| Discovery | Reflection on companion | `_get_fields()` / `_get_states()` |

## Data Flow

```
SelfTest records              ScaledRecord (transformed)
[5, -1, 3, 0, 7, 10]    →    [12.5, 7.5, 17.5, 25.0]
                              (filtered: -1 and 0)
                              (weights: 1, 2, 3, 4)
```

## Running

```bash
ifed task test .
ifed task run .
```

## See also

- [Kotlin virtual datasets](../../docs/tasks/kotlin/virtual-datasets.md) — `companion object { fun make() }`.
- [Kotlin pitfalls](../../docs/tasks/kotlin/pitfalls.md) — companion-state lifetime.
- [kotlin-generator](../kotlin-generator/) — generator counterpart.
