# IFED

**IFED** (Intelligent Federated Execution Driver) is a platform for training models on data that can never leave its source.

Some data cannot be centralized — it lives on user devices, in regulated stores, behind privacy policies, or at a scale where moving it is impractical. **Federated computation** flips the problem: the model travels to the data. Each agent runs a local computation on its private dataset and sends back only the result. The server aggregates those results into a new model and never sees the underlying records.

IFED makes this practical. You write a PyTorch model (or a Kotlin plan), describe how to combine partial results, and IFED handles the rest: distributing the model, scheduling iterations, aggregating updates, recovering from failures, shipping the final model back. Runs on Temporal-backed JVM services. Ships with a CLI for end-to-end task authoring.

## Features

### Task engines

- **[PyTorch tasks](docs/tasks/pytorch/README.md)** — `nn.Module` model plus server-side callbacks. Compiled to TorchScript and run agent-side in a libtorch sandbox. Built-in `Optimizer.Sgd`/`Adam`/`AdamW`, multi-epoch local training (`local_epochs=N`), and reinforcement learning recipes (PPO, DPO, DRPO, KTO with frozen-reference auto-detection).
- **[Kotlin tasks](docs/tasks/kotlin/README.md)** — pure top-level functions on data classes for arbitrary federated computation: counting, aggregation, statistical estimation. No model, no training loop — well suited for analytics where you only need to combine partial results across agents.

### Datasets

- **[Multi-dataset](docs/features/multi-dataset.md)** — multiple datasets per task wired by typed parameter on the model.
- **[Virtual datasets](docs/features/virtual-datasets.md)** — derived on the fly: transformers (filter and reshape) and generators (synthesize from scratch) with persistent per-call state.
- **[Dataset slicing](docs/features/dataset-slicing.md)** — `slice: N` truncates a physical dataset at the agent.
- **[Schema versioning](docs/features/schema-versioning.md)** — automatic version resolution by superset matching when `version` is not pinned.

### Hardware

- **[GPU acceleration](docs/features/gpu.md)** — CUDA on Linux, MPS on macOS — same plan, one flag.

### Execution

- **[Running tasks](docs/tasks/running.md)** — same plan, three modes: smoke test, local simulation, remote cluster. Full flag reference, TUI vs `--plain`, storage env vars.
- **[Fleet browsing](docs/cli/browse.md)** — `ifed browse` counts available agents by population, version, engine, GPU, and OS, so you can confirm capacity before submitting a task.
- **[Error reporting & log streaming](docs/features/error-reporting.md)** — agents report failures by closed-enum `ErrorCategory` and stream their logs to Cloud Logging via `--share-log`; live `task run` TUI with `--plain` fallback; read logs back with `ifed task logs`.

## Authentication

Agents authenticate to the assigner by presenting a bearer token on every `/assigner/v2/*` request. Validation happens at the API gateway (`auth/apikey` forwardAuth service) — two token types are accepted:

- **JB JWT** — issued by the JB IDE or Toolbox, validated RS256 against a well-known JWKS URL. The public key set is cached and refreshed automatically.
- **GCP API key** — for hive agents that do not have a JB license, validated via the GCP API key service (same mechanism as log ingest).

No token exchange step. The credential is attached as-is on every call. Full setup: [auth](docs/dev/auth.md).

## Tool ifed

`ifed` is the command-line tool for working with IFED — scaffold a new task from a template, run the plan's smoke test, drive a full local simulation, submit to a real cluster, view results, and stream agent logs. It is the only thing most users install.

```bash
curl -fsSL https://packages.jetbrains.team/files/p/fed/fedor/ifed/tool/stable/install.sh | sh
```

Full command reference, channel selection, and version pinning: [tool documentation](docs/cli/README.md).

## Agent SDK

JVM library for embedding IFED into your own application instead of running the CLI. Define typed datasets in your code, push records as your app runs, and host the federated client in-process — your application becomes a participating agent without spawning the standalone tool.

Reference: [agent SDK](docs/dev/agent-sdk.md).

## Quick start

After installing the CLI (see [Tool ifed](#tool-ifed)), scaffold and run a task:

1. **Scaffold a task** with the engine you want — this creates `my_task/` with the plan file, `task.yaml`, `simulation.yaml`, and a `type` marker:

   ```bash
   ifed task pytorch my_task    # or: ifed task kotlin my_task
   ```

2. **Smoke-test the plan** in a single process, no Temporal or Docker — fastest way to catch logic bugs:

   ```bash
   ifed task play my_task
   ```

3. **Run a full local simulation** with embedded Temporal and the agents declared in `simulation.yaml`:

   ```bash
   ifed task run my_task --server simulation
   ```

4. **Submit to a real cluster** when ready. `--server` defaults to `prod`, so the bare command goes to production:

   ```bash
   ifed task run my_task                # prod
   ifed task run my_task --server stgn  # staging
   ```

For a deeper walkthrough — including the plan body and dataset wiring — see [quickstart](docs/tasks/quickstart.md). Conceptual model: [concepts](docs/concepts.md). Full docs tree: [docs/](docs/README.md) — task writers, platform developers, deployment, [examples](examples/README.md), [glossary](docs/glossary.md).

## Contribution

Standard branch → build → test → PR loop. Build the project and the CLI fat jar:

```bash
./gradlew build -x test
./gradlew :tool:shadowJar
```

Run tests at the right layer — `./gradlew :module:test` for a single module, `./gradlew test` for the full suite. Prefer unit and tool tests over driver end-to-end tests; the latter exist as a safety net, not as the first thing you run.

Full workflow, conventions, and architecture context: [contributing guide](docs/contributing/README.md). Gradle command reference and IntelliJ run configs: [build guide](docs/dev/build.md).
