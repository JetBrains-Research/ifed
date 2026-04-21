# Data: Safetensors Format

Loads a dataset from a **Safetensors file** — a fast, safe tensor serialization
format commonly used in the ML ecosystem (HuggingFace models, diffusion
pipelines, etc.).

## What This Demonstrates

- **Safetensors import**: dataset loaded from a `.safetensors` file
- **Column-oriented storage**: each field is stored as a separate tensor
- **Explicit format**: `format: safetensors` in simulation config
- **Helper script**: `create_data.py` generates the data file

## Setup

Create the dataset file using the included helper script:

```bash
pip install safetensors torch
python create_data.py
```

This generates `train.safetensors` with 20 records containing `x0`, `x1`
(float32) and `label` (int64).

## How It Works

### Safetensors File Structure

Safetensors stores data as named tensors in a flat binary format:

```
{
  "x0":    tensor([0.12, -0.45, 1.23, ...]),   # shape [N]
  "x1":    tensor([0.87, 0.02, -0.56, ...]),    # shape [N]
  "label": tensor([1, 0, 1, ...]),               # shape [N]
}
```

Each key maps to a field in the IFED dataset schema. All tensors must have the
same first dimension (N records). The IFED reader converts this column-oriented
layout into row-oriented records.

### simulation.yaml Configuration

```yaml
- datasets:
    - path: './train.safetensors'
      name: Train
      schema:
        x0: float32
        x1: float32
        label: int64
      format: safetensors    # required — no auto-detection for .safetensors
```

> **Note**: Unlike `.parquet`, the `.safetensors` extension is auto-detected,
> but specifying `format: safetensors` explicitly is recommended for clarity.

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
python create_data.py

# Then run
ifed task test .
ifed task run .
```
