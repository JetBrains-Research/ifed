# Safetensors

[IFED](../../README.md) / [Docs](../README.md) / [Features](../../README.md#features) / Safetensors

Tensor-native columnar format — each field is a separate tensor inside the file. Faster to load than parquet for already-tensorized features; integer-typed columns survive round-trip.

## How to use

```yaml
- datasets:
    - path: './iris.safetensors'
      name: Iris
      format: safetensors
  split: true
  instances: 2
```

Schema is inferred from the safetensors header. The agent loads each column as a tensor directly — no parquet decoding.

Typical use: outputs of training pipelines (embeddings, encoded features) where you already have tensors and want to skip the round-trip through pandas.

## Example

[pytorch-safetensors](../../examples/pytorch-safetensors/README.md) — Iris safetensors file.

## Reference

- [Data sources](../tasks/data-sources.md) — comparison with parquet, when to pick safetensors.
- [simulation.yaml](../tasks/simulation-yaml.md) — full schema reference.

## See also

- [Parquet](parquet.md) — when you have CSV-shaped data instead.
- [IFED datastore](ifed-datastore.md) — datastore can ingest safetensors files via `ifed data store`.
