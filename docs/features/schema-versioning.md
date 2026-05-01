# Schema versioning

[IFED](../../README.md) / [Docs](../README.md) / [Features](../../README.md#features) / Schema versioning

Stored datasets are versioned by their schema. When `task.yaml` does not pin `version`, IFED automatically picks all stored versions whose schema is a **superset** of the plan's required fields and concatenates them.

## How to use

The default. Omit `version` to activate auto-resolution:

```yaml
datasets:
  - name: UserActions
    minCount: 20
  # version: "*"        # default — auto-resolve
  # version: "1.2.0"    # pin to a specific version
```

How it works:

1. The plan declares typed record classes — Kotlin `data class XRecord(...)` or PyTorch `class X(Dataset)`. Field names and dtypes are extracted.
2. Each stored dataset version records its schema in metadata (computed deterministically from field names + types).
3. At runtime the agent finds all stored versions whose schema is a **superset** of the plan's. Extra fields are ignored.
4. Records from all matching versions are concatenated into a single sequence.
5. `minCount` is checked against the **total** record count.

If `datasets` is omitted entirely, IFED infers it from the plan: every record class becomes an entry with `version: null`, `minCount: 1`.

## Example

This feature has no dedicated example because it activates automatically. To see it, run `ifed data list` against a datastore with multiple stored versions of the same dataset — the resolver picks them all.

## Reference

- [task.yaml: automatic version resolution](../tasks/task-yaml.md#automatic-version-resolution) — the canonical rules.
- [Agent SDK](../dev/agent-sdk.md) — how the agent computes a version hash for a `@Dataset`.

## See also

- [IFED datastore](ifed-datastore.md) — schema lives in the datastore metadata.
- [Dataset slicing](dataset-slicing.md) — `slice` applies to the concatenated set.
