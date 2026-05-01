# Dataset slicing

[IFED](../../README.md) / [Docs](../README.md) / [Features](../../README.md#features) / Dataset slicing

Sub-sample or cap a dataset at the agent without touching the plan. Add `slice: N` to a `task.yaml` dataset entry; the agent uses only the first N records.

## How to use

```yaml
population: /
cardinality: 2
iterations: 1
datasets:
  - name: SelfTest
    minCount: 1
    slice: 3                       # use only the first 3 records per agent
```

Constraints (validated at task creation):

- `slice` is a positive integer and must be `>= minCount`.
- Applies to **physical datasets only**. Virtual builders see whatever their source provides.
- To limit a generator, return `None`/`null` from `make()`. To limit a transformer's input, slice its base.

## Example

[kotlin-slice](../../examples/kotlin-slice/README.md) — `slice: 3` on a `SelfTest` dataset.

## Reference

- [task.yaml: slice](../tasks/task-yaml.md#slice) — full validation rules.

## See also

- [Virtual datasets](virtual-datasets.md) — generator/transformer alternatives.
- [Schema versioning](schema-versioning.md) — auto-resolution interacts with `slice` after concatenation.
