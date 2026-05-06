# Data: IFED Datastore

[IFED](../../README.md) / [Examples](../../docs/examples/README.md) / Data: IFED Datastore

Creates and uses a **pre-built IFED datastore** via the `ifed data` CLI. This is
the native storage format backed by Chronicle Queue — useful for managing
datasets independently of tasks.

## Setup

Run `ifed task init .` to install the IFED PyTorch environment from your default
server (prod). Use `ifed task init . --server stgn` to target staging instead.

The tool installs a server-defined set of allowed PyTorch packages into a shared
venv at `~/.ifed/pytorch/venv`. Your `<task>/.venv` is a symlink to it for IDE
auto-detection. Switching between prod and stgn re-initializes the shared venv.

`pyproject.toml` exists only for IDE auto-detection. Dependencies are managed
by the tool via the server's catalog — do not add a `[project.dependencies]`
section here.

## What This Demonstrates

- **`ifed data store`** command to create a datastore from a YAML spec
- **`ifed data list`** and **`ifed data info`** for inspecting stored datasets
- **IFED native format**: referencing a datastore directory in `simulation.yaml`
- **Dataset management workflow**: define → store → inspect → use

## Prepare the dataset

Run the setup script to create the IFED datastore:

```bash
./setup.sh
```

This runs `ifed data store datasets.yaml`, which downloads the Iris parquet
file and stores it in IFED's native format under `./datasets/Iris/<version>/`.

### Inspect the Store

```bash
# List all datasets in the store
ifed data list datasets

# Show detailed info for the Iris dataset
ifed data info datasets/Iris

# Read the first 5 records
ifed data read datasets/Iris --rows 5
```

### Run the Task

```bash
ifed task test .
ifed task run .
```

## How It Works

### Dataset YAML Specification (`datasets.yaml`)

The `datasets.yaml` file defines what to import:

```yaml
- name: Iris
  url: 'https://huggingface.co/...'
```

Schema is inferred from the data source. Data sources support all three options:
- `url:` — download from remote
- `path:` — read from local file (parquet or safetensors)
- `values:` — inline records

### Datastore Directory Structure

After running `ifed data store datasets.yaml`:

```
datasets/
└── Iris/
    └── <version-hash>/
        ├── .meta                # Metadata JSON (name, version, fields)
        └── <queue-files>        # Chronicle Queue binary data
```

The version is a deterministic SHA-256 hash of the sorted schema fields.

### Referencing in simulation.yaml

Point `path:` to the datastore root directory and set `format: ifed`:

```yaml
- datasets:
    - path: './datasets'
      name: Iris
      format: ifed
```

> **Note**: Schema is not needed here — it is read from the datastore metadata.

## `ifed data` CLI Reference

| Command | Description |
|---------|-------------|
| `ifed data new` | Generate a template `datasets.yaml` with Iris + Counts |
| `ifed data store <yaml>` | Create a datastore from a YAML specification |
| `ifed data list <store>` | List datasets with metadata (name, version, fields, count) |
| `ifed data info <path>` | Show detailed version info for a specific dataset |
| `ifed data read <path>` | Read and print dataset records as a formatted table |

### Options

```bash
# Generate a template
ifed data new --name my-datasets

# Create store in custom directory
ifed data store datasets.yaml --store ./my-store

# Overwrite existing store
ifed data store datasets.yaml --force

# Read first N records
ifed data read datasets/Iris --rows 10
```

## When to Use IFED Stores

| Scenario | Recommended Format |
|----------|-------------------|
| Quick prototyping | Inline `values:` |
| Using public datasets | `url:` to parquet/safetensors |
| Private local data | `path:` to parquet/safetensors |
| Managed dataset pipeline | IFED datastore (`ifed data store`) |
| Multiple tasks sharing data | IFED datastore (single store, multiple task refs) |
| Dataset versioning | IFED datastore (automatic version hashing) |

The IFED datastore is best when you need:
- **Consistent dataset management** across multiple tasks
- **Fast reads** via Chronicle Queue
- **CLI inspection** of stored data
- **Automatic versioning** based on schema

## Running

```bash
# Create the datastore (or run ./setup.sh)
ifed data store datasets.yaml

# Inspect
ifed data list datasets
ifed data read datasets/Iris --rows 5

# Run the task
ifed task test .
ifed task run .
```

## See also

- [Data sources](../../docs/tasks/data-sources.md) — IFED datastore use case.
- [CLI: data](../../docs/cli/data.md) — `ifed data store`/`list`/`info`.
- [Agent SDK](../../docs/dev/agent-sdk.md) — production data ingestion.
