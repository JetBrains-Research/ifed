# Examples

[IFED](../../README.md) / [Docs](../README.md) / Examples

The [`examples/`](../../examples/) directory contains self-contained federated task examples that run without any extra configuration via the hive agent simulator. This page is the canonical catalog. Per-example details live in each example's own README.

## Running

```bash
# Smoke test (runs the plan in eager mode)
ifed task play <example-dir>

# Run in simulation
ifed task run <example-dir> --server simulation
```

`--server simulation` is what keeps an example local. Without it, `ifed task run` submits to production.

## PyTorch

| Example | Description |
|---------|-------------|
| [pytorch-iris-classification](../../examples/pytorch-iris-classification/README.md) | Hello world — 3-class Iris classification with SGD and FedAvg |
| [pytorch-builder](../../examples/pytorch-builder/README.md) | `ifed.build_train()` — a plain `nn.Module` plus `source()`/`loss()`, no `FederatedModel` and no server callbacks written by hand |
| [pytorch-collect](../../examples/pytorch-collect/README.md) | `ifed.build_collect()` — federated statistics as map-reduce: an `ifed.Mapper` measures each agent's rows, `reduce` returns the final state |
| [pytorch-evaluate](../../examples/pytorch-evaluate/README.md) | `ifed.build_evaluate()` — scoring a trained net across the fleet: one round, no gradient, every agent measures the weights `net=` carries |
| [pytorch-text-classification](../../examples/pytorch-text-classification/README.md) | Native text tokenization — HF `tokenizer.json` baked into `model.pt`, `StringColumn.tokenize` |
| [pytorch-regression](../../examples/pytorch-regression/README.md) | Linear regression with Adam optimizer and MSE loss |
| [pytorch-transformer](../../examples/pytorch-transformer/README.md) | Feature engineering and row filtering in `source()` |
| [pytorch-generator](../../examples/pytorch-generator/README.md) | Deriving training tensors from raw inputs in `source()` |
| [pytorch-multi-dataset](../../examples/pytorch-multi-dataset/README.md) | Training on fields from multiple datasets |
| [pytorch-adamw](../../examples/pytorch-adamw/README.md) | AdamW with weight decay, deeper model, tuned hyperparameters |
| [pytorch-gpu](../../examples/pytorch-gpu/README.md) | GPU-accelerated training (CUDA or MPS) |
| [pytorch-ppo](../../examples/pytorch-ppo/README.md) | Proximal Policy Optimization (advantages computed in `source()`) |
| [pytorch-ppo-multi-ds](../../examples/pytorch-ppo-multi-ds/README.md) | PPO with advantages in `source()` over multiple datasets |
| [pytorch-dpo](../../examples/pytorch-dpo/README.md) | Direct Preference Optimization (frozen reference policy) |
| [pytorch-drpo](../../examples/pytorch-drpo/README.md) | Direct Reward Policy Optimization (KL penalty against frozen ref) |
| [pytorch-kto](../../examples/pytorch-kto/README.md) | Kahneman-Tversky Optimization (unpaired preferences, batch-rolled `z_0`, federated lambda broadcast via state-dict) |
| [pytorch-notebook](../../examples/pytorch-notebook/README.md) | `ifed.submit(plan, datastore)` from a Jupyter notebook — no plan directory, so no `ifed task play` |
| [pytorch-script](../../examples/pytorch-script/README.md) | `ifed.Plan` + `FederatedDatastore`/`LocalDatastore` from a plain Python script — `uv run python iris.py` |
| [pytorch-session](../../examples/pytorch-session/README.md) | `ifed.session(plan, datastore)` — the client owns the loop, `step()` per iteration, stops on convergence |
| [pytorch-text-session](../../examples/pytorch-text-session/README.md) | A stock HF `BertForSequenceClassification` handed over traced, tokenized natively, stepped by `ifed.session()` until a metric says stop |
| [pytorch-client-optimizer](../../examples/pytorch-client-optimizer/README.md) | The optimizer on the client — a strategy that returns the averaged gradient, and `torch.optim.Adam` stepping it in the script |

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
| SGD optimizer | pytorch-iris-classification, pytorch-transformer |
| Adam optimizer | pytorch-regression, pytorch-ppo |
| AdamW + weight decay | pytorch-adamw, pytorch-dpo |
| Cross-entropy loss | pytorch-iris-classification, pytorch-adamw |
| MSE loss | pytorch-regression |
| Custom loss | pytorch-adamw |
| Transform / feature-engineer in `source()` | pytorch-transformer, pytorch-generator, kotlin-transformer |
| Native text tokenization (`ifed.Tokenizer`, `StringColumn.tokenize`) | pytorch-text-classification, pytorch-text-session |
| Off-the-shelf model handed over traced (`net=torch.jit.trace(...)`) | pytorch-text-session |
| Local rows written in the script (`Reviews.from_rows`) | pytorch-text-session |
| Gradients returned to the client, optimizer in the script | pytorch-client-optimizer |
| Synthetic data generator | kotlin-generator |
| Multiple datasets | pytorch-multi-dataset, kotlin-multi-dataset, pytorch-ppo-multi-ds |
| Dataset truncation (`slice`) | kotlin-slice |
| GPU requirement | pytorch-gpu |
| `local_epochs > 1` | pytorch-adamw, pytorch-ppo, pytorch-dpo, pytorch-kto |
| Batch size tuning | pytorch-adamw |
| Weighted aggregation | kotlin-weighted-average |
| Auxiliary RL tensors in `source()` (advantages, ref log-probs) | pytorch-ppo, pytorch-ppo-multi-ds, pytorch-dpo, pytorch-drpo, pytorch-kto |
| Frozen reference policy (auto-excluded from federated state) | pytorch-dpo, pytorch-drpo, pytorch-kto |
| Per-key aggregation (SUM vs MEAN) | pytorch-kto |
| Inline values (`values`) | pytorch-multi-dataset, pytorch-inline-values, pytorch-text-session (text rows), kotlin-counter, kotlin-weighted-average, kotlin-inline-values |
| Local file (`path`) | pytorch-regression, pytorch-parquet-local, pytorch-safetensors |
| Remote URL (`url`) | pytorch-iris-classification, pytorch-transformer, pytorch-adamw, pytorch-gpu, pytorch-parquet-url |
| IFED datastore | pytorch-ifed-store |

## See also

- [Tasks: running](../tasks/running.md) — `ifed task run`.
- [PyTorch model](../tasks/pytorch/model.md) — pattern most examples follow.
- [Kotlin plan](../tasks/kotlin/plan.md) — pattern most Kotlin examples follow.
