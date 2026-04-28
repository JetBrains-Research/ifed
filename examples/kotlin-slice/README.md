# Dataset `slice` — Tail Truncation

Demonstrates the per-dataset **`slice`** field in `task.yaml`, which truncates
each agent's dataset to its **last N records** (Unix `tail` semantics) before
the engine sees it. Useful when you want each agent to train on a fixed,
predictable amount of recent data — even if the underlying dataset has grown.

## What This Demonstrates

- The `slice` field on a `datasets:` entry in `task.yaml`.
- Tail semantics: only the last N records reach `federate()`, in original order.
- Validation: `slice > 0` and `slice >= minCount`, enforced at task creation.

## Setup

Each of 2 agents has 10 records: `count = 1, 2, …, 10`. With `slice: 3`,
each agent's `federate()` sees only the **last 3 records**: `[8, 9, 10]`.

```yaml
# task.yaml
datasets:
  - name: SelfTest
    minCount: 1
    slice: 3                       # last 3 records only
```

## Expected Result

| Step                    | Without `slice`        | With `slice: 3`        |
|-------------------------|------------------------|------------------------|
| Per-agent records seen  | `[1..10]` (sum = 55)   | `[8, 9, 10]` (sum = 27)|
| Aggregated (×2 agents)  | 110                    | 54                     |
| Final `totalCount`      | 110                    | **54**                 |

## How `slice` Compares to `minCount`

| Field      | Effect                                                       |
|------------|--------------------------------------------------------------|
| `minCount` | **Filter**: skip the task if the agent has < N records.      |
| `slice`    | **Truncate**: keep only the last N records; do not skip.     |

The two are independent and can be combined. `slice >= minCount` is required
(otherwise the task would silently violate its own minimum-data contract).

## Behavior Across Engines

- **Physical datasets**: the last N records of the underlying dataset.
- **Transformer builders** (`make()` returning `Optional`): tail is applied
  to the **output** stream, after filtering. So `slice: 3` keeps the last 3
  *non-filtered* outputs.
- **Generators** (no base dataset): tail acts as a **head-cap** — the first
  N records produced (capped further by `IFED_GENERATOR_LIMIT`).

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
ifed task test .   # local smoke test (test() in Plan.kt)
ifed task run .    # simulated 2-agent run; final totalCount = 54
```
