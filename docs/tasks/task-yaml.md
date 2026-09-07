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
| `init`             | path   | —         | Directory the compile runs in, so the model's `__init__`, `init()` and the callbacks read their files relative to it (overridden by `--input`). |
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
| `engineVersion`    | string / list | auto-pin | PyTorch bridge id(s) the agent must run (see [engineVersion](#engineversion)). |
| `runtimeVersion`   | string | `*`      | IFED agent runtime version range (see [runtimeVersion](#runtimeversion)). |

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

## `gpu`

```yaml
gpu: true       # force GPU execution (CUDA on Linux, MPS on macOS); fail if unavailable
# gpu: false    # force CPU even on GPU-capable agents
# (omit) auto-detect: GPU if available, else CPU (default)
```

PyTorch only. See [GPU support](pytorch/gpu.md).

> The `pytorch` / `kotlin` requirement booleans have been **removed**. The engine gate is
> derived automatically from the plan's engine, so no manual flag is needed.

## `engineVersion`

Pins the task to agents running a specific PyTorch **bridge** build (the native runtime-compat
boundary, a content-hash id). PyTorch only.

```yaml
engineVersion: 9f3a1c              # single id
# engineVersion: ["9f3a1c", "a2b4"] # set: any of these
# engineVersion: "*"               # any bridge (opt out of auto-pin)
# (omit) auto-pin: stamp the bridge id bundled with this CLI build
```

When omitted on a PyTorch plan, the CLI **auto-pins** its own bundled bridge id (one-element set),
so the task only lands on agents whose bridge matches the CLI that submitted it. Use
`engineVersion: "*"` to opt out. The match is exact, so a fleet mid-bridge-upgrade may show zero
matches — use [`ifed browse`](../cli/browse.md) to inspect the available bridge ids.

`engineVersion` on a Kotlin plan is an error.

## `runtimeVersion`

Restricts assignment to agents whose IFED **runtime** version (the agent build, `agent/VERSION`)
falls in the given range. Same range syntax as the top-level [`version`](#version) field.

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
