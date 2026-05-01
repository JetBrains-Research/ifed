# Inline values

[IFED](../../README.md) / [Docs](../README.md) / [Features](../../README.md#features) / Inline values

For tests and small synthetic data, embed records directly in `simulation.yaml` under `values:`. No external file, no setup.

## How to use

Schema is mandatory — values are typed.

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
  split: true
  instances: 2
```

`split: true` distributes the records across `instances` simulated agents. Inline values are read-only and don't survive the simulation.

## Example

[pytorch-inline-values](../../examples/pytorch-inline-values/README.md) — Iris records inline in YAML.
[kotlin-inline-values](../../examples/kotlin-inline-values/README.md) — Kotlin equivalent.

## Reference

- [Data sources](../tasks/data-sources.md) — comparison with parquet/safetensors/datastore.
- [simulation.yaml](../tasks/simulation-yaml.md) — full schema reference.

## See also

- [Parquet](parquet.md) — beyond a few dozen rows, switch to parquet.
- [Safetensors](safetensors.md) — for already-tensorized features.
