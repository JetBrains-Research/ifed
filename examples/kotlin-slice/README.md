# Dataset `slice` — Head Truncation

[IFED](../../README.md) / [Examples](../../docs/examples/README.md) / Dataset `slice` — Head Truncation

Demonstrates the per-dataset **`slice`** field in `task.yaml`, which truncates
each agent's dataset to its **first N records** before the engine sees it.
Useful when you want each agent to train on a fixed, predictable amount of
data — even if the underlying dataset has grown.

## What This Demonstrates

- The `slice` field on a `datasets:` entry in `task.yaml`.
- Head semantics: only the first N records reach `federate()`, in original order.
- Validation: `slice > 0` and `slice >= minCount`, enforced at task creation.

## Setup

Each of 2 agents has 10 records: `count = 1, 2, …, 10`. With `slice: 3`,
each agent's `federate()` sees only the **first 3 records**: `[1, 2, 3]`.

```yaml
# task.yaml
datasets:
  - name: Counts
    minCount: 1
    slice: 3                       # first 3 records only
```

## Expected Result

| Step                    | Without `slice`        | With `slice: 3`        |
|-------------------------|------------------------|------------------------|
| Per-agent records seen  | `[1..10]` (sum = 55)   | `[1, 2, 3]` (sum = 6)  |
| Aggregated (×2 agents)  | 110                    | 12                     |
| Final `totalCount`      | 110                    | **12**                 |

## How `slice` Compares to `minCount`

| Field      | Effect                                                       |
|------------|--------------------------------------------------------------|
| `minCount` | **Filter**: skip the task if the agent has < N records.      |
| `slice`    | **Truncate**: keep only the first N records; do not skip.    |

The two are independent and can be combined. `slice >= minCount` is required
(otherwise the task would silently violate its own minimum-data contract).

## Scope

`slice` applies to **physical datasets only** (the first N records of the
underlying dataset). To control a builder's input, slice its source dataset.
Generators ignore `slice` entirely; they stop when `make()` returns `null` or
when `IFED_GENERATOR_LIMIT` (default 10000) is reached. The CLI rejects
`slice` on a builder or generator dataset with a clear error message.

## File Structure

```
kotlin-slice/
├── type                         # KOTLIN
├── task.yaml                    # has the slice: 3 entry
├── simulation.yaml              # 10 records per agent
├── build.gradle.kts
├── settings.gradle.kts
├── README.md
└── src/main/kotlin/Plan.kt
```

## Running

```bash
ifed task play .   # local smoke test (test() in Plan.kt)
ifed task run . --server simulation   # simulated 2-agent run; final totalCount = 12
```

## See also

- [task.yaml](../../docs/tasks/task-yaml.md#slice) — `slice:` field semantics and validation.
- [Kotlin pitfalls](../../docs/tasks/kotlin/pitfalls.md) — version-pinning interaction.
- [kotlin-counter](../kotlin-counter/) — same dataset, no slice.
