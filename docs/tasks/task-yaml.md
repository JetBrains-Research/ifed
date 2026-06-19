# task.yaml

[IFED](../../README.md) / [Docs](../README.md) / [Tasks](README.md) / task.yaml

`task.yaml` lives at the root of every task directory and declares the task-level configuration: which agents to match, how many iterations, what datasets to require.

## Parameters

| Parameter          | Type   | Default   | Description                                                |
|--------------------|--------|-----------|------------------------------------------------------------|
| `population`       | string | `/`       | Population URI, e.g. `/jetbrains/nightly/intellij_idea`.   |
| `cardinality`      | int    | `2`       | Number of agents to assign per iteration.                  |
| `iterations`       | int    | `2`       | Number of iterations to run.                               |
| `version`          | string | `*`       | Agent version requirement (see [version examples](#version)). |
| `init`             | path   | —         | Seed directory passed to the plan's `init(dir)` (overridden by `--input`). |
| `datasets`         | list   | from plan | Dataset requirements (see [datasets](#datasets)).          |
| `assignSeparation` | object | —         | Controls re-assignment frequency.                          |
| `require.gpu`      | bool   | `null`    | `true` = force GPU; `false` = force CPU; omit = auto.      |

## Version

```yaml
# Accept any version (default)
version: "*"

# Exact match
version: "251.0.0"

# Range
version: "251.0.0..252.99999.0"

# Specific build
version: "252.892.409"
```

Versions are matched against the agent's `--version` flag (default `1.0.0`). See [CLI: agent](../cli/agent.md).

## Datasets

```yaml
datasets:
  - name: "TrainingData"
    minCount: 10           # need at least 10 records
  - name: "ValidationData"
    minCount: 5
  - name: "TestData"
    minCount: 3
```

Per-entry fields:

| Field      | Type   | Required | Description                                                            |
|------------|--------|----------|------------------------------------------------------------------------|
| `name`     | string | yes      | Dataset name. Must match the record class (PyTorch `Dataset` subclass or Kotlin `<Name>Record`). |
| `minCount` | int    | yes      | Minimum total records the agent must have to be eligible.              |
| `version`  | string | no       | Pin to a specific stored version. Omit for auto-match by schema.       |
| `slice`    | int    | no       | Truncate to first N records (`>= minCount`, physical datasets only).   |

### `slice`

```yaml
datasets:
  - name: "UserActions"
    minCount: 20
    slice: 100             # use first 100 records, even if more exist
```

Constraints:

- Validated at task creation: positive integer, `slice >= minCount`.
- Applies to **physical datasets only**. Virtual dataset builders see whatever their source provides.
- To limit a generator, return `null`/`None` from `make()`. To limit a transformer, slice its base.

### Automatic version resolution

When `version` is omitted from a `datasets` entry (or `datasets` is omitted entirely), IFED resolves compatible dataset versions by **field-set matching**:

1. The plan declares typed record classes — Kotlin `data class XRecord(...)` or PyTorch `class X(Dataset)`. Fields and types are extracted.
2. Each stored dataset version records its schema in metadata.
3. At runtime, the agent finds all versions whose schema is a **superset** of the plan's required fields. Extras are ignored.
4. Records from all matching versions are concatenated into a single sequence.
5. `minCount` is checked against the **total** record count.

If `datasets` is omitted entirely, it is inferred from the plan: each record class becomes a policy with `version: null` and `minCount: 1`.

## `assignSeparation`

```yaml
assignSeparation:
  iterationDelta: 2     # an agent can only participate every (delta+1) iterations
```

`iterationDelta: 2` means the same agent participates in iterations 0, 3, 6, … (skipping 2 in between).

## `require.gpu`

```yaml
require:
  gpu: true       # force GPU execution (CUDA on Linux, MPS on macOS); fail if unavailable
# require:
#   gpu: false    # force CPU even on GPU-capable agents
# (omit) auto-detect: GPU if available, else CPU (default)
```

PyTorch only. See [GPU support](pytorch/gpu.md).

## Complete example

```yaml
population: /jetbrains/nightly/intellij_idea
cardinality: 10
iterations: 5
version: "252.0.0..253.0.0"
datasets:
  - name: "UserActions"
    minCount: 20
  - name: "ErrorLogs"
    minCount: 10
assignSeparation:
  iterationDelta: 2
```

## See also

- [simulation.yaml](simulation-yaml.md) — local simulation agents.
- [PyTorch GPU](pytorch/gpu.md) — `require.gpu`.
- [Kotlin pitfalls](kotlin/pitfalls.md) — version pinning vs auto-resolution.
- [Concepts](../concepts.md) — what `iterations`/`cardinality` mean.
