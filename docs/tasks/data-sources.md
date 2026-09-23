# Data sources

[IFED](../../README.md) / [Docs](../README.md) / [Tasks](README.md) / Data sources

For Python scripts, start with [Supply your data](pytorch/datasets.md). The YAML examples below configure agent datastores and Kotlin simulation; they are not PyTorch task configuration.

Agent datastore specifications support the five sources below. Kotlin simulation nests these under `datasets` in `simulation.yaml`; Python examples pass a dataset list to `ifed agent` and submit from Python. For in-process Python execution, `LocalDatastore` accepts rows and local Parquet files.

## Comparison

| Source              | When to use                                                       | Pros                                | Cons                                  |
|---------------------|-------------------------------------------------------------------|-------------------------------------|---------------------------------------|
| Inline `values:`    | Tiny test datasets, quick prototyping.                            | Self-contained YAML; readable.      | Doesn't scale beyond a few dozen rows. |
| Local `path:`       | You already have a parquet/safetensors file on disk.              | No network; reproducible.           | Need to download or export first.     |
| Remote `url:`       | Public datasets (HuggingFace, S3, etc).                           | Reproducible; cached locally.       | Requires internet on first run.       |
| Safetensors         | ML ecosystem standard; column-oriented.                            | Fast load; integer-typed columns kept. | Less universal than parquet.       |
| IFED datastore      | Workflow with separately-managed data lifecycle.                  | Schema versioning; matches production layout. | Extra setup step.            |

## Inline `values:`

Records written directly in the YAML. Schema is mandatory.

```yaml
- datasets:
    - name: Iris
      schema:
        sepal_length: float32
        sepal_width: float32
        species: int64
      values:
        - { sepal_length: 5.1, sepal_width: 3.5, species: 0 }
        - { sepal_length: 7.0, sepal_width: 3.2, species: 1 }
```

See [`examples/kotlin-inline-values/`](../../examples/kotlin-inline-values/README.md).

## Local parquet

```yaml
- datasets:
    - name: Iris
      path: ./iris.parquet
      # format: parquet           # auto-detected from .parquet extension
```

Schema is inferred from the parquet column types. Use this when you have data exported from pandas, Spark, or DuckDB.

## Remote parquet

```yaml
- datasets:
    - name: Iris
      url: 'https://huggingface.co/datasets/.../iris.parquet'
```

Files are downloaded once and cached in `~/.ifed/cache/`. Schema is inferred. Most common form for public datasets.

## Safetensors

```yaml
- datasets:
    - name: Iris
      path: ./iris.safetensors
```

Column-oriented; each field is a separate tensor inside the file. Fast loading; typical output of training pipelines.

Each tensor must be rank 1 — one scalar per record. A rank 2 or higher tensor infers to an array
column, which datasets do not support, and the agent rejects it when the dataset is created.

## IFED datastore

The native storage format, backed by Chronicle Queue. Useful when you want the simulation to mirror production layout, or to manage datasets with a lifecycle that's separate from individual tasks.

```bash
# Once: build the datastore from a YAML spec
ifed data store datasets.yaml
# Inspect
ifed data list ./datasets
ifed data info ./datasets/Iris
```

Then reference the directory in `simulation.yaml`:

```yaml
- datasets:
    - name: Iris
      path: ./datasets       # IFED datastore directory
      format: ifed
```

## See also

- [simulation.yaml](simulation-yaml.md) — full schema reference.
- [CLI: data](../cli/data.md) — `ifed data` subcommands.
- [Agent SDK](../dev/agent-sdk.md) — how a real agent populates its datastore.
