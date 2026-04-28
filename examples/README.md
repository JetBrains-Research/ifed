# IFED Examples

This directory contains self-contained federated task examples that demonstrate
the key features of the IFED platform. Each example can be run without any
extra configuration using the hive agent simulator.

## Running Examples

```bash
# Smoke test (runs the plan's test() function locally)
ifed task test <example-dir>

# Run in simulation mode (spins up hive agents locally)
ifed task run <example-dir>
```

## Examples

### PyTorch Engine

| Example | Description |
|---------|-------------|
| [pytorch-iris-classification](pytorch-iris-classification/) | Hello world — 3-class Iris classification with SGD and FedAvg |
| [pytorch-regression](pytorch-regression/) | Linear regression with Adam optimizer and MSE loss |
| [pytorch-transformer](pytorch-transformer/) | Virtual dataset transformer with record filtering and state |
| [pytorch-generator](pytorch-generator/) | Generator virtual dataset — no physical dataset needed |
| [pytorch-multi-dataset](pytorch-multi-dataset/) | Training on fields from multiple datasets |
| [pytorch-adamw](pytorch-adamw/) | AdamW optimizer with weight decay, deeper model, tuned hyperparameters |
| [pytorch-gpu](pytorch-gpu/) | GPU-accelerated training (requires CUDA or MPS hardware) |

### Kotlin Engine

| Example | Description |
|---------|-------------|
| [kotlin-counter](kotlin-counter/) | Basic Kotlin engine — distributed counting with SelfTest dataset |
| [kotlin-weighted-average](kotlin-weighted-average/) | Custom weighted aggregation with asymmetric data distribution |
| [kotlin-transformer](kotlin-transformer/) | Virtual dataset transformer with filtering and state |
| [kotlin-generator](kotlin-generator/) | Generator virtual dataset — no physical dataset needed |
| [kotlin-multi-dataset](kotlin-multi-dataset/) | Multiple Sequence parameters in federate() |
| [kotlin-inline-values](kotlin-inline-values/) | Inline dataset values with asymmetric agent data |
| [kotlin-slice](kotlin-slice/) | Truncate each agent's dataset to its last N records (`slice` field) |

### Dataset Formats (PyTorch)

| Example | Description |
|---------|-------------|
| [pytorch-parquet-url](pytorch-parquet-url/) | Load dataset from a remote Parquet file (HuggingFace, S3, etc.) |
| [pytorch-parquet-local](pytorch-parquet-local/) | Load dataset from a local Parquet file on disk |
| [pytorch-safetensors](pytorch-safetensors/) | Load dataset from Safetensors format (ML ecosystem standard) |
| [pytorch-inline-values](pytorch-inline-values/) | Define dataset records directly in simulation.yaml |
| [pytorch-ifed-store](pytorch-ifed-store/) | Create and use an IFED datastore via `ifed data store` |

## Feature Matrix

| Feature | Example |
|---------|---------|
| Basic FedAvg | pytorch-iris-classification, kotlin-counter |
| SGD optimizer | pytorch-iris-classification, pytorch-transformer |
| Adam optimizer | pytorch-regression |
| AdamW + weight decay | pytorch-adamw |
| Cross-entropy loss | pytorch-iris-classification, pytorch-adamw |
| MSE loss | pytorch-regression |
| Custom loss | pytorch-adamw |
| Dataset transformer | pytorch-transformer, kotlin-transformer |
| Dataset generator | pytorch-generator, kotlin-generator |
| Multiple datasets | pytorch-multi-dataset, kotlin-multi-dataset |
| Dataset tail truncation (`slice`) | kotlin-slice |
| GPU requirement | pytorch-gpu |
| local_epochs > 1 | pytorch-adamw |
| Batch size tuning | pytorch-adamw |
| Weighted aggregation | kotlin-weighted-average |
| Inline data (values) | pytorch-multi-dataset, pytorch-inline-values, kotlin-counter, kotlin-weighted-average, kotlin-inline-values |
| Local data (path) | pytorch-regression |
| Remote data (URL) | pytorch-iris-classification, pytorch-transformer, pytorch-adamw, pytorch-gpu |
| Parquet from URL | pytorch-parquet-url |
| Parquet from local file | pytorch-parquet-local |
| Safetensors format | pytorch-safetensors |
| Inline values | pytorch-inline-values |
| IFED datastore | pytorch-ifed-store |
