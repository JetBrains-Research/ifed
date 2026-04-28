# Task writers

[IFED](../../README.md) / [Docs](../README.md) / Task writers

This track is for data scientists and ML engineers writing federated plans. Assumes you know your modeling framework (PyTorch or Kotlin); covers what is specific to writing a *federated* version.

## Reading order

1. [Concepts](../concepts.md) — the lifecycle. Required reading for everything below.
2. [Quickstart](quickstart.md) — scaffold a hello-world plan, run it locally, inspect the result.
3. Pick your engine (next section).

## Engine

- **[PyTorch](pytorch/README.md)** — `plan.py` with one `nn.Module` subclass. Type-annotate `forward()` and `loss()` with your dataset class; the compiler does the wiring. Includes server-side callbacks, virtual datasets, GPU, RL recipes.
- **[Kotlin](kotlin/README.md)** — `Plan.kt` with top-level functions and `data class`es. No compilation step. Integrates with JVM agent infrastructure.

The two engines share the lifecycle but differ in API surface.

## Configuration and data

Every task has two YAML files. References:

- [task.yaml](task-yaml.md) — population, iterations, datasets, version, hardware. Used by the real task.
- [simulation.yaml](simulation-yaml.md) — what data the simulated agents have, how it splits. Used only when running locally.
- [Data sources](data-sources.md) — choose between inline values, parquet, safetensors, IFED native datastore.

## Development loop

Test, run, inspect, adjust, repeat.

- [Running tasks](running.md) — `ifed task test` (single iteration), `ifed task run` (full task), `--server` (real cluster).
- [Viewing results](viewing-results.md) — `ifed task view`, `wait`, `status`.
- [Troubleshooting](troubleshooting.md) — every error category with the most likely fix.

## Reference

- [CLI reference](../cli/README.md) — every `ifed` command and flag.
- [Features](../features/README.md) — capability-by-capability index. Use when you know the outcome but not the vocabulary.
- [Examples](../examples/README.md) — runnable plans, one feature per example.
- [Glossary](../glossary.md) — short definitions.
