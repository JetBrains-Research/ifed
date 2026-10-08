# task.yaml

[IFED](../../README.md) / [Docs](../README.md) / [Tasks](README.md) / task.yaml

This file configures Kotlin CLI tasks. PyTorch tasks use [Python builders and datastores](pytorch/running.md).

`task.yaml` lives at the root of a Kotlin task directory and declares the task-level configuration: which agents to match, how many iterations, what datasets to require.

## Parameters

| Parameter          | Type   | Default   | Description                                                |
|--------------------|--------|-----------|------------------------------------------------------------|
| `population`       | string | `/`       | Population URI, e.g. `/jetbrains/nightly/intellij_idea`.   |
| `cardinality`      | int    | `2`       | Number of agents to assign per iteration.                  |
| `iterations`       | int    | `2`       | Number of iterations to run.                               |
| `version`          | string | `*`       | Agent version requirement (see [version examples](#version)). |
| `init`             | path   | —         | Directory the compile runs in, so `init()` and the callbacks read their files relative to it (overridden by `--input`). |
| `datasets`         | list   | from plan | Dataset requirements (see [datasets](#datasets)).          |
| `assignSeparation` | object | —         | Controls re-assignment frequency.                          |
| `gpu`              | bool   | `null`    | `true` = force GPU; `false` = force CPU; omit = auto.      |
| `cpuCount`         | int    | —         | Minimum agent CPU cores.                                   |
| `memoryMb`         | int    | —         | Minimum agent RAM (MB).                                    |
| `diskAvailableMb`  | int    | —         | Minimum agent free disk (MB).                              |
| `gpuMemoryMb`      | int    | —         | Minimum agent GPU VRAM (MB).                               |
| `sandboxHeapMb`    | int    | —         | Minimum agent sandbox heap (MB).                           |
| `os`               | string / list | —  | Allowed agent OS values (any of), e.g. `[linux, macos]`.   |
| `arch`             | string / list | —  | Allowed agent architectures (any of), e.g. `[amd64, aarch64]`. |
| `gpuName`          | string / list | —  | Allowed GPU model names (any of).                          |
| `runtimeVersion`   | string | `*`      | IFED agent runtime version range (see [runtimeVersion](#runtimeversion)). |
| `metrics`          | object | —        | Optional reporting backend and project (see [training metrics backends](metrics-backends.md)). |

All requirement fields are optional and live at the top level of `task.yaml` (there is no longer a `require:` block — see [migration](#migration)).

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
| `name`     | string | yes      | Dataset name. Must match the Kotlin `<Name>Record` class. |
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

When `version` is omitted from a `datasets` entry (or `datasets` is omitted entirely), IFED resolves compatible dataset versions by **schema matching**:

1. The plan declares typed records or PyTorch datasets. Required fields, types, and declared dimensions are extracted.
2. Each stored dataset version records its schema in metadata.
3. At runtime, the agent selects versions containing every required field with a matching type and known shape. Type aliases such as `float32` and `kotlin.Float` are equivalent. Additional fields are ignored.
4. Records from all matching versions are concatenated into a single sequence.
5. `minCount` is checked against the **total compatible** record count.

Numeric widths must match (`float64` does not satisfy `float32`). Categorical requirements accept integer codes. Kotlin primitive-array metadata lacks dimensions, so its element type is checked during selection and each record's length remains a runtime check.

An empty field requirement matches all versions of the named dataset. An explicit `version` must exist and satisfy the same requirements; another version is never substituted. If no versions match, the agent skips the task.

If `datasets` is omitted entirely, it is inferred from the plan: each record class becomes a policy with `version: null` and `minCount: 1`.

## `assignSeparation`

```yaml
assignSeparation:
  iterationDelta: 2     # an agent can only participate every (delta+1) iterations
```

`iterationDelta: 2` means the same agent participates in iterations 0, 3, 6, … (skipping 2 in between).

## `metrics`

The optional reporting configuration accepts `trackio` or `stdout` as `metrics.backend`. `metrics.project` defaults to the task directory name. The current Kotlin engine does not emit metric bundles, so this block alone produces no values in either backend. See [training metrics backends](metrics-backends.md) for the available destinations and PyTorch reporting example.

```yaml
metrics:
  backend: trackio
  project: iris-demo
```

## `gpu`

```yaml
gpu: true       # force GPU execution (CUDA on Linux, MPS on macOS); fail if unavailable
# gpu: false    # force CPU even on GPU-capable agents
# (omit) auto-detect: GPU if available, else CPU (default)
```

For PyTorch device selection, use `FederatedDatastore(gpu=...)` in Python; see [GPU support](pytorch/gpu.md).

> The `pytorch` / `kotlin` requirement booleans have been **removed**. The engine gate is
> derived automatically from the plan's engine, so no manual flag is needed.

## `engineVersion`

This field is not accepted for Kotlin plans. For PyTorch, use the Python datastore's [`engine_version`](pytorch/reference/execution.md#federateddatastore) to specify agent ABI version ranges. It defaults to an automatic ABI pin, not a bridge content hash.

## `runtimeVersion`

Restricts assignment to agents whose IFED **runtime** version (the agent build, `agent/VERSION`)
falls in the given range. Same range syntax as the top-level [`version`](#version) field.

Wildcard components must follow non-negative numeric components, for example `2.*` or `2.1.*`, with at most three components in total. Typos such as `v2.*` and `2.*.3` are rejected; use `*` explicitly to accept every version.

```yaml
runtimeVersion: "2.0.0..3.0.0"
```

## Migration

Earlier versions nested these fields under a `require:` block. They are now **top-level** keys.
A leftover `require:` block in `task.yaml` is rejected at task creation — move its fields up:

```yaml
# before
require:
  gpu: true
  memoryMb: 4096

# after
gpu: true
memoryMb: 4096
```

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
- [PyTorch GPU](pytorch/gpu.md) — `gpu`.
- [Kotlin pitfalls](kotlin/pitfalls.md) — version pinning vs auto-resolution.
- [Concepts](../concepts.md) — what `iterations`/`cardinality` mean.
