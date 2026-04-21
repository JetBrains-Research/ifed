# Data: Inline Values

Defines dataset records **directly in `simulation.yaml`** using the `values:`
field. No external files needed — perfect for small test datasets and quick
prototyping.

## What This Demonstrates

- **Inline data definition**: records written as YAML arrays
- **No external files**: everything is self-contained in the config
- **Quick prototyping**: change data by editing the YAML file

## How It Works

Use the `values:` field in `simulation.yaml` to define records inline:

```yaml
- datasets:
    - name: Train
      schema:
        x0: float32
        x1: float32
        label: int32
      values:
        - { x0: 1.0, x1: 2.0, label: 0 }
        - { x0: 3.0, x1: 1.0, label: 1 }
        - { x0: 2.0, x1: 3.0, label: 2 }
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
