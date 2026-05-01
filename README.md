# IFED

**IFED** (Intelligent Federated Execution Driver) is a platform for training models on data that can never leave its source.

Some data cannot be centralized — it lives on user devices, in regulated stores, behind privacy policies, or at a scale where moving it is impractical. **Federated computation** flips the problem: the model travels to the data. Each agent runs a local computation on its private dataset and sends back only the result. The server aggregates those results into a new model and never sees the underlying records.

IFED makes this practical. You write a PyTorch model (or a Kotlin plan), describe how to combine partial results, and IFED handles the rest: distributing the model, scheduling iterations, aggregating updates, recovering from failures, shipping the final model back. Runs on Temporal-backed JVM services. Ships with a CLI for end-to-end task authoring.

## Features

### Task engines

- **[PyTorch tasks](docs/tasks/pytorch/README.md)** — `nn.Module` model plus server-side callbacks for classification, regression, and [reinforcement learning](docs/features/reinforcement-learning.md) (PPO, DPO, DRPO with auto-detected frozen reference policies). Compiled to TorchScript and run agent-side in a libtorch sandbox.
- **[Kotlin tasks](docs/tasks/kotlin/README.md)** — pure top-level functions on data classes for arbitrary federated computation: counting, aggregation, statistical estimation. No model, no training loop — well suited for analytics where you only need to combine partial results across agents.

### Datasets

- **[Multiple datasets per task](docs/features/multi-dataset.md)** wired by typed parameter on the model.
- **[Virtual datasets](docs/features/virtual-datasets.md)** derived on the fly — transformers (filter and reshape) and generators (synthesize from scratch) with persistent per-call state.

### Hardware

- **[GPU acceleration](docs/features/gpu.md)** — CUDA on Linux, MPS on macOS — same plan, one flag.

### Testing

- **Synthetic data sources** to feed simulated agents — **[inline values](docs/features/inline-values.md)** in YAML for unit-style tests, **[local or remote Parquet](docs/features/parquet.md)** for repeatable fixtures, **[safetensors](docs/features/safetensors.md)** for tensor-native columns, or the **[IFED datastore](docs/features/ifed-datastore.md)** backed by Chronicle Queue for production parity.
- **[Execution modes](docs/features/execution-modes.md)** — single-iteration smoke test (`ifed task test`), full local simulation with embedded Temporal and N simulated agents (`ifed task run`), or submission to a real cluster (`--server`).
- **[Agent log streaming](docs/features/error-reporting.md)** — agents stream their logs to Cloud Logging via `--share-log`, scoped per task; read them back with `ifed task logs <task-id>`.

For the complete capability index see [all features](docs/features/README.md).

## Tool ifed

`ifed` is the command-line tool for working with IFED — scaffold a new task from a template, run the plan's smoke test, drive a full local simulation, submit to a real cluster, view results, and stream agent logs. It is the only thing most users install.

```bash
curl -fsSL https://packages.jetbrains.team/files/p/fed/fedor/ifed/tool/stable/install.sh | sh
```

Full command reference, channel selection, and version pinning: [tool documentation](docs/cli/README.md).

## Quick build

```bash
./gradlew build -x test
./gradlew :tool:shadowJar
```

Full development workflow: [build guide](docs/dev/build.md), [contributing guide](docs/contributing/README.md).
