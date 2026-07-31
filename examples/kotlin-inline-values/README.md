# Kotlin Inline Values

[IFED](../../README.md) / [Examples](../../docs/examples/README.md) / Kotlin Inline Values

A simple weighted averaging task with dataset records **defined directly in
`simulation.yaml`** using the `values:` field. Demonstrates the Kotlin engine
with inline data and asymmetric agent datasets.

## What This Demonstrates

- **Inline data for Kotlin**: records written directly in `simulation.yaml`
- **Asymmetric agents**: each agent gets different data via separate specs
- **Simple averaging**: agents compute the mean of their local `count` values

## How Inline Values Work

In `simulation.yaml`, use `values:` to define records as YAML arrays. Each
simulation spec (top-level list item) creates an agent:

```yaml
# Agent 1: 3 records
- datasets:
    - name: Counts
      schema:
        count: int32
      values:
        - { count: 1 }
        - { count: 2 }
        - { count: 3 }

# Agent 2: 2 records (different data)
- datasets:
    - name: Counts
      schema:
        count: int32
      values:
        - { count: 100 }
        - { count: 200 }
```

### Kotlin Schema Types

| YAML Type | Kotlin Type | Example |
|-----------|-------------|---------|
| `int32` | `Int` | `42` |
| `int64` | `Long` | `1000000` |
| `float32` | `Float` | `3.14` |
| `float64` | `Double` | `3.14159` |
| `bool` | `Boolean` | `true` |
| `string` | `String` | `"hello"` |

### Split vs Separate Specs

Two ways to distribute data across agents:

```yaml
# Option A: split — one spec, data partitioned
- datasets:
    - name: Metric
      values: [...]     # all records here
  split: true
  instances: 2

# Option B: separate specs — each agent has its own data
- datasets:
    - name: Metric
      values: [...]     # agent 1 data
- datasets:
    - name: Metric
      values: [...]     # agent 2 data
```

This example uses Option B (separate specs) for asymmetric distribution.

## Running

```bash
ifed task play .
ifed task run . --server simulation
```

## See also

- [Data sources](../../docs/tasks/data-sources.md) — inline `values:` use case.
- [simulation.yaml](../../docs/tasks/simulation-yaml.md) — full schema.
- [kotlin-counter](../kotlin-counter/) — same engine, simpler.
