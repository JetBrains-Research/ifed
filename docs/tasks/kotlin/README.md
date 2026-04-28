# Kotlin plans

[IFED](../../../README.md) / [Docs](../../README.md) / [Tasks](../README.md) / Kotlin

A Kotlin plan is `Plan.kt` containing pure top-level functions on data classes. The Kotlin engine is suited for arbitrary federated computation — counting, aggregation, statistical estimation — that doesn't need a neural network. There is no training loop.

## Reading order

1. [Plan](plan.md) — function signatures, state types, the `init`/`prepare`/`federate`/`aggregate`/`finalize` flow.
2. [Datasets](datasets.md) — `<Name>Record` convention, dataset-name inference.
3. [Virtual datasets](virtual-datasets.md) — `companion object { fun make() }` transformers and generators.
4. [Pitfalls](pitfalls.md) — PascalCase, shared state, version pinning.

## See also

- [Concepts](../../concepts.md) — federated lifecycle.
- [Examples](../../examples/README.md) — runnable Kotlin plans.
- [Agent SDK](../../dev/agent-sdk.md) — `@Dataset` annotation for pushing typed data from JVM agents.
