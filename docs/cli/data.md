# `ifed data`

[IFED](../../README.md) / [Docs](../README.md) / [CLI](README.md) / data

The `data` namespace creates and inspects local datastores. A datastore is a directory holding versioned typed datasets in IFED's native (Chronicle Queue) format.

## `data new`

Generate a dataset YAML template (Iris + SelfTest) you can edit.

```bash
ifed data new datasets.yaml
```

## `data store`

Create a datastore on disk from a YAML spec.

```bash
ifed data store datasets.yaml
```

Reads the YAML, downloads any remote files, and writes the records into the configured store directory (defaults to `./datasets`).

## `data list`

List datasets and their versions in a store.

```bash
ifed data list ./datasets
```

## `data info`

Show schema and record-count info for a specific dataset version.

```bash
ifed data info ./datasets/Iris
ifed data info ./datasets/Iris/<version>
```

## `data read`

Print records as text.

```bash
ifed data read ./datasets/Iris --limit 10
```

## See also

- [Data sources](../tasks/data-sources.md) — choosing between inline / parquet / safetensors / `ifed`.
- [Agent SDK](../dev/agent-sdk.md) — pushing typed data from a JVM agent.
- Example: [`examples/pytorch-ifed-store/`](../../examples/pytorch-ifed-store/README.md).
