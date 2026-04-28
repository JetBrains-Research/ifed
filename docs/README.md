# IFED documentation

IFED is a platform for training models on data that cannot be moved — data on user devices, in regulated systems, or too large to centralize. The model travels to the data, not the other way around.

The docs split into two tracks. Pick the one that matches you. Each track is self-contained.

## Tracks

- **[Task writers](tasks/README.md)** — you have a model (PyTorch or Kotlin) and want to train it on private, distributed data. From scaffolding a hello-world plan to submitting it to a real cluster.
- **[Platform developers](dev/README.md)** — you maintain or extend IFED itself: services, engines, sandbox, deployment, internals. Assumes Kotlin/JVM and Temporal.

Both tracks open with the same prerequisite: [concepts](concepts.md). Read that first regardless of which track you take.

## Reading order

1. [Concepts](concepts.md) — the lifecycle every IFED task follows. The mental model the rest of the docs build on.
2. Your track's `README.md` index ([tasks](tasks/README.md) or [dev](dev/README.md)).
3. Reference pages below as needed.

## Reference

These serve both audiences.

- [Glossary](glossary.md) — short definitions of recurring terms.
- [Features](features/README.md) — what IFED can do, organized by capability. Use when you know the outcome but not the vocabulary.
- [Examples](examples/README.md) — runnable plans, one feature per example.
- [CLI reference](cli/README.md) — every `ifed` command and flag.
- [Deployment](deploy/README.md) — Docker, Kubernetes, Terraform, Helm.
- [Contributing](contributing/README.md) — branch, build, test, PR.
