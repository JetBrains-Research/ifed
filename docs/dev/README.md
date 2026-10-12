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
- [Client-driven tasks](client-driven-tasks.md) — `iterationCount == 0`: the HTTP contract for a client that owns the iteration loop.
- [Engine factories](engine-factories.md) — Inproc vs Sandbox; KOTLIN, PYTORCH engine types.
- [Sandbox](sandbox.md) — worker process pool, isolation profiles.
- [Artifact storage](artifact-storage.md) — `ArtifactStorageSpec` backends.
- [Error reporting](error-reporting.md) — `ErrorClassifier` and the abort signal flow.

## Engines

- [PyTorch engine](pytorch-engine.md) — explicit plan compilation, callback/state contracts and native execution.
- [Kotlin engine](kotlin-engine.md) — reflection-based plan loading, dynamic protobuf serialization.

## Auth and pipelines

- [Auth](auth.md) — Traefik routing; oauth-forward, oauth-bearer, oauth-apikey.
- [Log pipeline](log-pipeline.md) — Logback MDC appender → assigner → Cloud Logging.

## SDK

- [PyTorch SDK](pytorch-sdk.md) — task handles, attachment, Futures and progress rendering.
- [Agent SDK](agent-sdk.md) — `@Dataset` annotation, `agent.dataset<T>()`, schema versioning, Maven publishing.

## Build & ops

- [Local PyTorch SDK](pytorch-local-sdk.md) — try unpublished wheels and the quickstart from a checkout.
- [Build](build.md) — Gradle, IntelliJ run configs.
- [Open source release contract](../contributing/open-source-release-contract.md) — publication milestones, artifact locations, and support boundary.
- [Module conventions](module-conventions.md) — tree layout, package naming, `@NoArg`.
- [Ports](ports.md) — Docker / dev / Kubernetes port plan.
- [Telemetry](telemetry-design.md) — metrics design: Micrometer `/metrics`, Temporal SDK scope, self-hosted Prometheus + Grafana, metric catalog, dashboard, phased rollout.
- [Testing](testing.md) — unit, integration, performance.
- [Tools](tools.md) — Agent Hive.
- [Tech debt](tech-debt.md) — open work items.

## Cross-persona

- [Concepts](../concepts.md) — same lifecycle as task writers see.
- [Glossary](../glossary.md) — shared terminology.
- [CLI reference](../cli/README.md) — task-writer-facing surface.
- [Contributing](../contributing/README.md) — branch, build, test, PR.
- [Deployment](../deploy/README.md) — Docker, Kubernetes, Terraform, Helm.
