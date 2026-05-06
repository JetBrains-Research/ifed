# Data: Inline Values

[IFED](../../README.md) / [Examples](../../docs/examples/README.md) / Data: Inline Values

Defines dataset records **directly in `simulation.yaml`** using the `values:`
field. No external files needed — perfect for small test datasets and quick
prototyping.

## Setup

Run `ifed task init .` to install the IFED PyTorch environment from your default
server (prod). Use `ifed task init . --server stgn` to target staging instead.

The tool installs a server-defined set of allowed PyTorch packages into a shared
venv at `~/.ifed/pytorch/venv`. Your `<task>/.venv` is a symlink to it for IDE
auto-detection. Switching between prod and stgn re-initializes the shared venv.

`pyproject.toml` exists only for IDE auto-detection. Dependencies are managed
by the tool via the server's catalog — do not add a `[project.dependencies]`
section here.

## What This Demonstrates

- **Inline data definition**: records written as YAML arrays
- **No external files**: everything is self-contained in the config
- **Quick prototyping**: change data by editing the YAML file

## How It Works

Use the `values:` field in `simulation.yaml` to define records inline:

```yaml
- datasets:
    - name: Iris
      schema:
        sepal_length: float32
        sepal_width: float32
        petal_length: float32
        petal_width: float32
        species: int64
      values:
        - { sepal_length: 5.1, sepal_width: 3.5, petal_length: 1.4, petal_width: 0.2, species: 0 }
        - { sepal_length: 7.0, sepal_width: 3.2, petal_length: 4.7, petal_width: 1.4, species: 1 }
        - { sepal_length: 6.3, sepal_width: 3.3, petal_length: 6.0, petal_width: 2.5, species: 2 }
```

### YAML Syntax Options

Records can be written in compact or expanded form:

```yaml
# Compact (flow mapping) — good for records with few fields
values:
  - { x0: 1.0, x1: 2.0, label: 0 }
  - { x0: 3.0, x1: 1.0, label: 1 }

# Expanded (block mapping) — better for records with many fields
values:
  - x0: 1.0
    x1: 2.0
    label: 0
  - x0: 3.0
    x1: 1.0
    label: 1
```

### Tensor Fields in Inline Data

For multi-dimensional tensor fields, use YAML arrays:

```yaml
schema:
  features: float32[4]
  label: int32
values:
  - features: [5.1, 3.5, 1.4, 0.2]
    label: 0
  - features: [7.0, 3.2, 4.7, 1.4]
    label: 1
```

### Data Sources Comparison

| Source | `values:` | `path:` | `url:` |
|--------|-----------|---------|--------|
| Data location | In simulation.yaml | Local filesystem | Remote HTTP(S) |
| External file | No | Yes | Yes |
| Best for | Small test data (< 50 records) | Private/large local data | Public datasets |
| Format | YAML mappings | Parquet, Safetensors, IFED | Parquet, Safetensors |
| Reproducibility | Self-contained | Requires file | Auto-cached |

### Supported Value Types

| Schema Type | YAML Value | Example |
|-------------|-----------|---------|
| `float32` | Number | `1.5` |
| `float64` | Number | `3.14159` |
| `int32` | Integer | `42` |
| `int64` | Integer | `1000000` |
| `bool` | Boolean | `true` / `false` |
| `string` | String | `"hello"` |
| `float32[N]` | Array | `[1.0, 2.0, 3.0]` |

## When to Use Inline Values

- **Prototyping**: quickly test a plan with minimal data
- **Unit testing**: predictable, version-controlled test data
- **Examples**: self-contained demos that need no setup
- **Small datasets**: fewer than ~50 records

For larger datasets, use `path:` (local file) or `url:` (remote) instead.

## Running

```bash
ifed task test .
ifed task run .
```

## See also

- [Data sources](../../docs/tasks/data-sources.md) — inline `values:` use case.
- [simulation.yaml](../../docs/tasks/simulation-yaml.md) — full schema.
- [kotlin-inline-values](../kotlin-inline-values/) — Kotlin counterpart.
