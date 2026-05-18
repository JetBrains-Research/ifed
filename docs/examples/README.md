# Examples

[IFED](../../README.md) / [Docs](../README.md) / Examples

The [`examples/`](../../examples/) directory contains self-contained federated task examples that run without any extra configuration via the hive agent simulator. This page is the canonical catalog. Per-example details live in each example's own README.

## Running

```bash
# Smoke test (runs the plan's test() function)
ifed task test <example-dir>

# Run in simulation
ifed task run <example-dir>
```

## PyTorch

| Example | Description |
|---------|-------------|
| [pytorch-iris-classification](../../examples/pytorch-iris-classification/README.md) | Hello world — 3-class Iris classification with SGD and FedAvg |
| [pytorch-regression](../../examples/pytorch-regression/README.md) | Linear regression with SGD optimizer and MSE loss |
| [pytorch-transformer](../../examples/pytorch-transformer/README.md) | Virtual dataset transformer with record filtering and state |
| [pytorch-generator](../../examples/pytorch-generator/README.md) | Generator virtual dataset — no physical dataset needed |
| [pytorch-multi-dataset](../../examples/pytorch-multi-dataset/README.md) | Training on fields from multiple datasets |
| [pytorch-fedavg](../../examples/pytorch-fedavg/README.md) | FedAvg with server-side Adam optimizer |
| [pytorch-fedsgd](../../examples/pytorch-fedsgd/README.md) | FedSGD with server-side Adam optimizer (gradient collection) |
| [pytorch-gpu](../../examples/pytorch-gpu/README.md) | GPU-accelerated training (CUDA or MPS) |
| [pytorch-ppo](../../examples/pytorch-ppo/README.md) | Proximal Policy Optimization (`preprocess()` + typed context dataclass, `preprocess_cache=False`) |
| [pytorch-ppo-multi-ds](../../examples/pytorch-ppo-multi-ds/README.md) | PPO with `preprocess()` over multiple datasets |
| [pytorch-dpo](../../examples/pytorch-dpo/README.md) | Direct Preference Optimization (frozen reference, `preprocess_cache=True`) |
| [pytorch-drpo](../../examples/pytorch-drpo/README.md) | Direct Reward Policy Optimization (KL penalty against frozen ref) |
| [pytorch-kto](../../examples/pytorch-kto/README.md) | Kahneman-Tversky Optimization (unpaired preferences, batch-rolled `z_0`, federated lambda broadcast via state-dict) |

## Kotlin

| Example | Description |
|---------|-------------|
| [kotlin-counter](../../examples/kotlin-counter/README.md) | Hello world — distributed counting with Counts dataset |
| [kotlin-weighted-average](../../examples/kotlin-weighted-average/README.md) | Custom weighted aggregation with asymmetric data distribution |
| [kotlin-transformer](../../examples/kotlin-transformer/README.md) | Virtual dataset transformer with filtering and state |
| [kotlin-generator](../../examples/kotlin-generator/README.md) | Generator virtual dataset |
| [kotlin-multi-dataset](../../examples/kotlin-multi-dataset/README.md) | Multiple `Sequence` parameters in `federate()` |
| [kotlin-inline-values](../../examples/kotlin-inline-values/README.md) | Inline dataset values, asymmetric agent data |
| [kotlin-slice](../../examples/kotlin-slice/README.md) | Truncate each agent's dataset to first N records (`slice` field) |

## Dataset formats (PyTorch)

| Example | Description |
|---------|-------------|
| [pytorch-parquet-url](../../examples/pytorch-parquet-url/README.md) | Load dataset from a remote Parquet file |
| [pytorch-parquet-local](../../examples/pytorch-parquet-local/README.md) | Load dataset from a local Parquet file |
| [pytorch-safetensors](../../examples/pytorch-safetensors/README.md) | Load dataset from Safetensors format |
| [pytorch-inline-values](../../examples/pytorch-inline-values/README.md) | Define records directly in `simulation.yaml` |
| [pytorch-ifed-store](../../examples/pytorch-ifed-store/README.md) | Create and use an IFED datastore via `ifed data store` |

## Feature matrix

| Feature | Example |
|---------|---------|
| Basic FedAvg | pytorch-iris-classification, kotlin-counter |
| SGD optimizer | pytorch-iris-classification, pytorch-transformer, pytorch-regression, pytorch-ppo, pytorch-dpo |
| Server-side Adam | pytorch-fedavg, pytorch-fedsgd |
| FedSGD (gradient collection) | pytorch-fedsgd |
| Cross-entropy loss | pytorch-iris-classification, pytorch-fedavg |
| MSE loss | pytorch-regression |
| Dataset transformer | pytorch-transformer, kotlin-transformer |
| Dataset generator | pytorch-generator, kotlin-generator, pytorch-ppo, pytorch-dpo, pytorch-drpo, pytorch-kto |
| Multiple datasets | pytorch-multi-dataset, kotlin-multi-dataset, pytorch-ppo-multi-ds |
| Dataset truncation (`slice`) | kotlin-slice |
| GPU requirement | pytorch-gpu |
| `local_epochs > 1` | pytorch-fedavg, pytorch-ppo, pytorch-dpo, pytorch-kto |
| Batch size tuning | pytorch-fedavg |
| Weighted aggregation | kotlin-weighted-average |
| `preprocess()` + context dataclass (RL) | pytorch-ppo, pytorch-ppo-multi-ds, pytorch-dpo, pytorch-drpo, pytorch-kto |
| Frozen reference + `exclude_param_prefixes` | pytorch-dpo, pytorch-drpo, pytorch-kto |
| `preprocess_cache=True` | pytorch-dpo, pytorch-drpo |
| Per-key aggregation (SUM vs MEAN) | pytorch-kto |
| Inline values (`values`) | pytorch-multi-dataset, pytorch-inline-values, kotlin-counter, kotlin-weighted-average, kotlin-inline-values |
| Local file (`path`) | pytorch-regression, pytorch-parquet-local, pytorch-safetensors |
| Remote URL (`url`) | pytorch-iris-classification, pytorch-transformer, pytorch-fedavg, pytorch-gpu, pytorch-parquet-url |
| IFED datastore | pytorch-ifed-store |

## See also

- [Tasks: running](../tasks/running.md) — `ifed task run`.
- [PyTorch model](../tasks/pytorch/model.md) — pattern most examples follow.
- [Kotlin plan](../tasks/kotlin/plan.md) — pattern most Kotlin examples follow.
