# Features

[IFED](../../README.md) / [Docs](../README.md) / Features

Capability-by-capability index. Use this page when you know the outcome but not what IFED calls it. Each feature has its own page; the showcase example is one line away.

## Training

- [Federated averaging](federated-averaging.md) — canonical 4-line `aggregate()` recipe over per-agent state dicts. Showcase: [pytorch-iris-classification](../../examples/pytorch-iris-classification/README.md).
- [Custom aggregation](custom-aggregation.md) — sample-weighted averages and arbitrary reductions when FedAvg is not enough. Showcase: [kotlin-weighted-average](../../examples/kotlin-weighted-average/README.md).
- [Optimizers](optimizers.md) — `Optimizer.Sgd` / `Adam` / `AdamW` in `FederateConfig`. Showcase: [pytorch-adamw](../../examples/pytorch-adamw/README.md).
- [Multi-epoch local training](multi-epoch.md) — `local_epochs=N` to trade communication for compute. Showcase: [pytorch-adamw](../../examples/pytorch-adamw/README.md).

## Datasets

- [Multi-dataset](multi-dataset.md) — multiple datasets per task via signature-driven binding (`forward(self, traj: Trajectory, baseline: Baseline)`). Showcase: [pytorch-multi-dataset](../../examples/pytorch-multi-dataset/README.md).
- [Virtual datasets](virtual-datasets.md) — `make()` transformers and generators with persistent state; `IFED_GENERATOR_LIMIT` cap (default 10000). Showcase: [pytorch-transformer](../../examples/pytorch-transformer/README.md), [pytorch-generator](../../examples/pytorch-generator/README.md).
- [Dataset slicing](dataset-slicing.md) — `slice: N` truncates a physical dataset at the agent. Showcase: [kotlin-slice](../../examples/kotlin-slice/README.md).
- [Schema versioning](schema-versioning.md) — automatic version resolution by superset matching when `version` is not pinned.

## Reinforcement learning

- [Reinforcement learning](reinforcement-learning.md) — `preprocess()` returning a typed context dataclass + `preprocess_cache` + frozen reference auto-detection (PPO, DPO, DRPO). Showcase: [pytorch-ppo](../../examples/pytorch-ppo/README.md), [pytorch-dpo](../../examples/pytorch-dpo/README.md).

## Hardware

- [GPU acceleration](gpu.md) — CUDA on Linux (opt-in), MPS on macOS (default); `gpu: true/false/null` under `require:`. Showcase: [pytorch-gpu](../../examples/pytorch-gpu/README.md).

## Data sources

- [Inline values](inline-values.md) — embed records directly in `simulation.yaml`. Showcase: [pytorch-inline-values](../../examples/pytorch-inline-values/README.md).
- [Parquet](parquet.md) — local `path:` or remote `url:` parquet files. Showcase: [pytorch-parquet-url](../../examples/pytorch-parquet-url/README.md).
- [Safetensors](safetensors.md) — tensor-native columnar format. Showcase: [pytorch-safetensors](../../examples/pytorch-safetensors/README.md).
- [IFED datastore](ifed-datastore.md) — JVM-only typed datastore via `@Dataset` + `agent.dataset<T>()`. Showcase: [pytorch-ifed-store](../../examples/pytorch-ifed-store/README.md).

## Execution modes

- [Execution modes](execution-modes.md) — `ifed task test` (single iteration), `ifed task run` (simulation), `ifed task run --server URL` (remote cluster).

## Operability

- [Error reporting](error-reporting.md) — closed-enum `ErrorCategory`, live `task wait` Mordant TUI (with `--plain` fallback), `--share-log` + `task logs` for centralized log streaming.

## See also

- [Examples catalog](../examples/README.md) — same content keyed by example.
- [Task writers](../tasks/README.md) — same content keyed by API surface.
- [Concepts](../concepts.md) — conceptual model behind these features.
