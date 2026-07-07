# Platform developers

[IFED](../../README.md) / [Docs](../README.md) / Platform developers

This track is for engineers extending IFED itself: services, engines, sandbox, deployment, internals. Assumes Kotlin, JVM, Temporal.

<img src="../images/arch.jpg" alt="Architecture" width="900">

## Reading order

1. [Concepts](../concepts.md) — the lifecycle. Required reading.
2. [Architecture](architecture.md) — services that implement the lifecycle.
3. [Workflows](workflows.md) — how Temporal drives them.
4. Subsystem deep-dives below, on demand.

## Architecture

- [Architecture](architecture.md) — bird's-eye view, service responsibilities.
- [Workflows](workflows.md) — Temporal workflow hierarchy with signal/query catalog.
- [Federated client](federated-client.md) — session-driven `compile`/`submit`, `FunctionalModel`, pickled server callbacks, simulation vs. server, `ifed-client`.
- [Engine factories](engine-factories.md) — Inproc vs Sandbox; KOTLIN, PYTORCH, TFF engine types.
- [Sandbox](sandbox.md) — worker process pool, isolation profiles.
- [Artifact storage](artifact-storage.md) — `ArtifactStorageSpec` backends.
- [Error reporting](error-reporting.md) — `ErrorClassifier` and the abort signal flow.
- [Browse datasets](ifed-browse-datasets-design.md) — *(design)* fleet dataset inventory + schema views for `ifed browse`.

## Engines

- [PyTorch engine](pytorch-engine.md) — `compile_plan.py`, training_loop.cpp, libtorch bridge, GPU detection.
- [Kotlin engine](kotlin-engine.md) — reflection-based plan loading, dynamic protobuf serialization.
- [opaque.federated](opaque-federated.md) — *(design)* functional DP federated learning; `opaque.federated.clipped_grad` + the `ifed.context` per-round gradient oracle.

## Auth and pipelines

- [Auth](auth.md) — Traefik routing; oauth-forward, oauth-bearer, oauth-apikey.
- [Log pipeline](log-pipeline.md) — Logback MDC appender → assigner → Cloud Logging.

## SDK

- [Agent SDK](agent-sdk.md) — `@Dataset` annotation, `agent.dataset<T>()`, schema versioning, Maven publishing.

## Build & ops

- [Build](build.md) — Gradle, IntelliJ run configs.
- [Module conventions](module-conventions.md) — tree layout, package naming, `@NoArg`.
- [Ports](ports.md) — Docker / dev / Kubernetes port plan.
- [Testing](testing.md) — unit, integration, performance.
- [Tools](tools.md) — TFF utilities, Agent Hive.
- [Tech debt](tech-debt.md) — open work items.

## Cross-persona

- [Concepts](../concepts.md) — same lifecycle as task writers see.
- [Glossary](../glossary.md) — shared terminology.
- [CLI reference](../cli/README.md) — task-writer-facing surface.
- [Contributing](../contributing/README.md) — branch, build, test, PR.
- [Deployment](../deploy/README.md) — Docker, Kubernetes, Terraform, Helm.
