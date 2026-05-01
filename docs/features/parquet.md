# Parquet

[IFED](../../README.md) / [Docs](../README.md) / [Features](../../README.md#features) / Parquet

Load a dataset from a Parquet file — local on disk via `path:`, or remote via `url:`. Schema is auto-inferred from the file. Most common form for public datasets and pandas/Spark/DuckDB exports.

## How to use

Local file:

```yaml
- datasets:
    - path: './iris.parquet'
      name: Iris
      # format: parquet   # optional — auto-detected from .parquet extension
  split: true
  instances: 2
```

Remote (HTTP/HTTPS):

```yaml
- datasets:
    - url: 'https://huggingface.co/datasets/.../iris.parquet'
      name: Iris
      # limit: 100        # optional — cap records to import
  split: true
  instances: 2
```

Files fetched from a URL are cached once in `~/.ifed/cache/`. Schema inference matches the parquet column types against the plan's declared record class — extras are ignored, missing required columns produce a clear error.

## Example

[pytorch-parquet-local](../../examples/pytorch-parquet-local/README.md) — local Iris parquet file.
[pytorch-parquet-url](../../examples/pytorch-parquet-url/README.md) — Iris from HuggingFace.

## Reference

- [Data sources](../tasks/data-sources.md) — comparison table, when to pick parquet.
- [simulation.yaml](../tasks/simulation-yaml.md) — full schema reference.

## See also

- [Inline values](inline-values.md) — for a few dozen test records.
- [Safetensors](safetensors.md) — column-oriented tensor format for already-tensorized features.
- [IFED datastore](ifed-datastore.md) — `ifed data store` can ingest parquet into the native format.
