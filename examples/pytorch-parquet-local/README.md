# Data: Local Parquet File

[IFED](../../README.md) / [Examples](../../docs/examples/README.md) / Data: Local Parquet File

Loads a dataset from a **local Apache Parquet file** on the filesystem. Use this
when you have data files stored locally or exported from tools like Pandas,
Spark, or DuckDB.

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

- **Local Parquet import**: dataset loaded from a file path on disk
- **`path:` field** in `simulation.yaml` for local file references
- **Typical workflow**: download/export data → reference in simulation config

## Prepare the dataset

Before running, download the Iris parquet file into this directory:

```bash
curl -L -o iris.parquet \
  'https://huggingface.co/datasets/hitorilabs/iris/resolve/main/data/train-00000-of-00001-e6f8777399c691a5.parquet'
```

Or export your own data from Python:

```python
import pandas as pd

df = pd.DataFrame({
    'sepal_length': [5.1, 4.9, 4.7, ...],
    'sepal_width':  [3.5, 3.0, 3.2, ...],
    'petal_length': [1.4, 1.4, 1.3, ...],
    'petal_width':  [0.2, 0.2, 0.2, ...],
    'species':      [0, 0, 0, ...],
})
df.to_parquet('iris.parquet')
```

## How It Works

In `simulation.yaml`, use `path:` instead of `url:`:

```yaml
- datasets:
    - path: './iris.parquet'
      name: Iris
      # format: parquet   # optional — auto-detected from .parquet extension
```

> **Note**: Schema is auto-inferred from the Parquet file. You only need to
> specify `schema:` if you want to select a subset of columns or override types.

### Path Resolution

- Relative paths are resolved from the working directory where `ifed task run` is executed
- Absolute paths work as expected
- The path must point to an existing file

### When to Use Local Files vs URLs

| Approach | Best For |
|----------|----------|
| `url:` | Public datasets, reproducible setups, CI/CD |
| `path:` | Private data, large files, data exported from local pipelines |
| `values:` | Tiny test datasets, inline examples |

## Creating Parquet Files

### From Python (Pandas)
```python
import pandas as pd
df = pd.read_csv('data.csv')
df.to_parquet('data.parquet')
```

### From Python (PyArrow)
```python
import pyarrow as pa
import pyarrow.parquet as pq

table = pa.table({
    'feature': pa.array([1.0, 2.0, 3.0], type=pa.float32()),
    'label': pa.array([0, 1, 0], type=pa.int64()),
})
pq.write_table(table, 'data.parquet')
```

### From DuckDB
```sql
COPY (SELECT * FROM my_table) TO 'data.parquet' (FORMAT PARQUET);
```

### From Spark
```python
df.write.parquet('data.parquet')
```

## Running

```bash
# Download the data first
curl -L -o iris.parquet 'https://huggingface.co/datasets/hitorilabs/iris/resolve/main/data/train-00000-of-00001-e6f8777399c691a5.parquet'

# Then run
ifed task test .
ifed task run .
```

## See also

- [Data sources](../../docs/tasks/data-sources.md) — when to use local files.
- [simulation.yaml](../../docs/tasks/simulation-yaml.md) — `path:` field.
- [pytorch-parquet-url](../pytorch-parquet-url/) — remote file counterpart.
