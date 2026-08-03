# Data: Parquet from URL

[IFED](../../README.md) / [Examples](../../docs/examples/README.md) / Data: Parquet from URL

Loads a dataset from a **remote Apache Parquet file** via URL. This is the most
common way to use public datasets (e.g., from HuggingFace).

## Setup

For editor support, run `uv sync` to create a user-managed `.venv`.

`ifed task run .` creates or reuses the task-local `.venv` for tool execution.
For local simulation, service files live under `~/.ifed/pytorch/env/sim/`.
Use `ifed task run . --server stgn` to run against staging.

Dependencies in `pyproject.toml` are checked against the target catalog when the task runs.

## What This Demonstrates

- **Remote Parquet import**: dataset loaded from an HTTPS URL
- **Automatic format detection**: `.parquet` extension is recognized automatically
- **Download caching**: files are downloaded once and cached in `~/.ifed/cache/`
- **Schema mapping**: Parquet column types mapped to IFED types

## How It Works

In `simulation.yaml`, specify `url:` pointing to a `.parquet` file:

```yaml
- datasets:
    - url: 'https://huggingface.co/datasets/.../train.parquet'
      name: Iris
      # format: parquet   # optional — auto-detected from .parquet extension
      # limit: 100        # optional — cap records to import
```

> **Note**: Schema is auto-inferred from the Parquet file. You only need to
> specify `schema:` if you want to select a subset of columns or override types.

### Format Detection

The format is inferred from the URL's file extension:
- `.parquet` → Parquet reader
- `.safetensors` → Safetensors reader
- No extension → IFED native format

You can override with `format: parquet` if the URL doesn't have a clear extension.

### Download Behavior

- Files are downloaded to `~/.ifed/cache/` (or a temp directory as fallback)
- Cache key is the SHA-256 hash of the URL
- Maximum download size: 2 GB
- HTTP redirects are followed (up to 5 hops)
- SSRF protection: private/internal IP addresses are blocked

### Parquet Type Mapping

| Parquet Type | IFED Type | Kotlin Type |
|-------------|-----------|-------------|
| INT32 | `int32` | `Int` |
| INT64 | `int64` | `Long` |
| FLOAT | `float32` | `Double` |
| DOUBLE | `float64` | `Double` |
| BOOLEAN | `bool` | `Boolean` |
| BINARY | — | `List<Int>` (0-255) |

Nested structures (e.g., HuggingFace image format `{"bytes": data, "path": null}`)
are automatically flattened.

### Optional Parameters

```yaml
- datasets:
    - url: 'https://...'
      name: MyDataset
      format: parquet      # explicit format (overrides auto-detection)
      limit: 1000          # import at most 1000 records
```

## Running

```bash
ifed task play .
ifed task run . --server simulation
```

## See also

- [Data sources](../../docs/tasks/data-sources.md) — comparison of inline / parquet / safetensors / IFED.
- [simulation.yaml](../../docs/tasks/simulation-yaml.md) — `url:` field.
- [pytorch-parquet-local](../pytorch-parquet-local/) — local file counterpart.
