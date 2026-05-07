# Data: Safetensors Format

[IFED](../../README.md) / [Examples](../../docs/examples/README.md) / Data: Safetensors Format

Loads a dataset from a **Safetensors file** — a fast, safe tensor serialization
format commonly used in the ML ecosystem (HuggingFace models, diffusion
pipelines, etc.).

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

- **Safetensors import**: dataset loaded from a `.safetensors` file
- **Column-oriented storage**: each field is stored as a separate tensor
- **Explicit format**: `format: safetensors` in simulation config
- **Helper script**: `create_data.py` generates the data file

## Prepare the dataset

Create the dataset file using the included helper script:

```bash
pip install safetensors torch
python create_data.py
```

This generates `iris.safetensors` with 30 records containing Iris flower
measurements (`sepal_length`, `sepal_width`, `petal_length`, `petal_width` as
float32) and `species` (int64).

## How It Works

### Safetensors File Structure

Safetensors stores data as named tensors in a flat binary format:

```
{
  "sepal_length": tensor([5.8, 6.1, 5.3, ...]),   # shape [N]
  "sepal_width":  tensor([3.0, 2.9, 3.2, ...]),    # shape [N]
  "petal_length": tensor([3.8, 4.1, 2.5, ...]),    # shape [N]
  "petal_width":  tensor([1.2, 1.4, 0.8, ...]),    # shape [N]
  "species":      tensor([1, 1, 0, ...]),           # shape [N]
}
```

Each key maps to a field in the IFED dataset schema. All tensors must have the
same first dimension (N records). The IFED reader converts this column-oriented
layout into row-oriented records.

### simulation.yaml Configuration

```yaml
- datasets:
    - path: './iris.safetensors'
      name: Iris
      format: safetensors    # required — no auto-detection for .safetensors
```

> **Note**: Schema is auto-inferred from the safetensors file. Unlike
> `.parquet`, the `.safetensors` extension is not auto-detected, so specifying
> `format: safetensors` explicitly is required.

### Supported Tensor Types

| Safetensors dtype | IFED Type | Description |
|-------------------|-----------|-------------|
| F32 | `float32` | 32-bit float |
| F64 | `float64` | 64-bit float |
| I32 | `int32` | 32-bit integer |
| I64 | `int64` | 64-bit integer |
| I16 | — | 16-bit integer |
| I8 | — | 8-bit integer |
| U8 | — | Unsigned 8-bit integer |
| BOOL | `bool` | Boolean |
| F16, BF16 | — | Half-precision floats |

### Scalar vs Multi-dimensional Tensors

- **Scalar tensors** (shape `[N]`): each element becomes a scalar field value
- **Multi-dimensional tensors** (shape `[N, D1, D2, ...]`): each row becomes a list/nested-list value

## Creating Safetensors Files

### From PyTorch
```python
from safetensors.torch import save_file
import torch

save_file({
    "feature": torch.randn(100),
    "label": torch.randint(0, 3, (100,)),
}, "data.safetensors")
```

### From NumPy
```python
from safetensors.numpy import save_file
import numpy as np

save_file({
    "feature": np.random.randn(100).astype(np.float32),
    "label": np.random.randint(0, 3, 100).astype(np.int64),
}, "data.safetensors")
```

### From HuggingFace Datasets
```python
from datasets import load_dataset

ds = load_dataset("my_dataset")
ds.save_to_disk("my_dataset", storage_options={"format": "safetensors"})
```

## Safetensors vs Parquet

| Aspect | Safetensors | Parquet |
|--------|-------------|---------|
| Origin | ML/PyTorch ecosystem | Big data ecosystem |
| Storage | Column-oriented tensors | Column-oriented with compression |
| Types | Tensor dtypes (F32, I64, etc.) | Rich schema (nested, strings, etc.) |
| Best for | Numeric ML data, model weights | Tabular data, mixed types |
| Compression | None (but fast read) | Built-in (Snappy, Gzip, etc.) |
| Safety | Memory-mapped, no code execution | Standard format |

## Running

```bash
# Create the data file first
./setup.sh

# Then run
ifed task test .
ifed task run .
```

## See also

- [Data sources](../../docs/tasks/data-sources.md) — when to use safetensors.
- [simulation.yaml](../../docs/tasks/simulation-yaml.md) — `path:` and `format:` fields.
- [pytorch-parquet-local](../pytorch-parquet-local/) — parquet alternative.
