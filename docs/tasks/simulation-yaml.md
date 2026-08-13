# simulation.yaml

[IFED](../../README.md) / [Docs](../README.md) / [Tasks](README.md) / simulation.yaml

`simulation.yaml` configures the agents that `ifed task run --server simulation` spawns for a local run. It is a YAML list — each top-level entry creates one or more agents with shared config. Remote runs ignore the file: their agents are real and bring their own data.

## Parameters

| Parameter            | Type   | Required    | Description                                                            |
|----------------------|--------|-------------|------------------------------------------------------------------------|
| `datasets`           | list   | yes         | Dataset definitions for this agent group.                              |
| `datasets[].name`    | string | yes         | Dataset identifier (matches plan record class).                        |
| `datasets[].schema`  | map    | conditional | Field name → type. Required for `values:`; auto-inferred for parquet.  |
| `datasets[].values`  | list   | conditional | Inline records. Pick one of `values`/`path`/`url`.                     |
| `datasets[].path`    | string | conditional | Local file path (safetensors, parquet).                                |
| `datasets[].url`     | string | conditional | Remote URL.                                                            |
| `datasets[].format`  | string | no          | `safetensors`, `parquet`, or `ifed`. Auto-detected from extension.     |
| `instances`          | int    | no          | Number of agents to spawn from this entry (default `1`).               |
| `split`              | bool   | no          | Partition records across instances instead of duplicating (default `false`). |
| `version`            | string | no          | Agent version (default `1.0.0`).                                       |
| `population`         | string | no          | Population (default `/`).                                              |

## Examples

### Inline values, split across two agents

```yaml
- datasets:
    - name: Iris
      schema: { sepal_length: float32, sepal_width: float32, species: int64 }
      values:
        - { sepal_length: 5.1, sepal_width: 3.5, species: 0 }
        - { sepal_length: 7.0, sepal_width: 3.2, species: 1 }
  split: true
  instances: 2
```

### Remote parquet, two agents (each gets the full file)

```yaml
- datasets:
    - name: Iris
      url: 'https://huggingface.co/datasets/.../iris.parquet'
  instances: 2
```

### Two heterogeneous agent groups

```yaml
# Group 1: 3 records
- datasets:
    - name: Counts
      schema: { count: int32 }
      values:
        - { count: 1 }
        - { count: 2 }
        - { count: 3 }

# Group 2: 5 records
- datasets:
    - name: Counts
      schema: { count: int32 }
      values:
        - { count: 10 }
        - { count: 20 }
        - { count: 30 }
        - { count: 40 }
        - { count: 50 }
```

## Schema types

Supported scalars: `float32`, `float64`, `int32`, `int64`, `bool`, `string`. A schema inferred from
safetensors may also use `float16`, `bfloat16`, `int8`, `int16` and `uint8`.

Every column holds one scalar per record. Array and tensor columns are not supported: a shape suffix
such as `float32[128]` is rejected when the dataset is created.

A value outside its declared range is rejected too — `uint8: 300` or `int32: 5000000000` fails rather
than wrapping. Narrowing that only loses precision is allowed, so `int32: 3.9` stores `3`.

When loading from parquet, the schema is **auto-inferred** — you only need to declare it when supplying `values:` inline.

## Source formats

One per-format reference page exists for each of the four sources `simulation.yaml` understands:

- [Inline values](../features/inline-values.md) — embed records directly in YAML for unit-style tests.
- [Parquet](../features/parquet.md) — local `path:` or remote `url:` files for repeatable fixtures.
- [Safetensors](../features/safetensors.md) — tensor-native columnar format.
- [IFED datastore](../features/ifed-datastore.md) — Chronicle Queue–backed typed store for production parity.

See [Data sources](data-sources.md) for the comparison table and trade-offs.

## See also

- [task.yaml](task-yaml.md) — task-level config (what data shape the plan needs).
- [Data sources](data-sources.md) — comparison of `values` / `path` / `url` / `ifed`.
- [Running tasks](running.md) — `ifed task run`.
- Examples for each format: [`pytorch-inline-values/`](../../examples/pytorch-inline-values/README.md), [`pytorch-parquet-url/`](../../examples/pytorch-parquet-url/README.md), [`pytorch-parquet-local/`](../../examples/pytorch-parquet-local/README.md), [`pytorch-safetensors/`](../../examples/pytorch-safetensors/README.md), [`pytorch-ifed-store/`](../../examples/pytorch-ifed-store/README.md).
