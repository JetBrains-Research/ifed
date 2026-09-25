# Concepts

[IFED](../README.md) / [Docs](README.md) / Concepts

These terms help explain a task as it runs. You can also start directly with the [PyTorch quickstart](tasks/pytorch/quickstart.md) or [Kotlin quickstart](tasks/quickstart.md#kotlin-quickstart).

## Data and agents

An **agent** executes your computation where its data lives. A **dataset schema** describes the fields your task needs. For a remote run, IFED selects available agents whose data and capabilities satisfy the task's requirements.

A **population** identifies a group of agents. **Cardinality** is how many agents an iteration requests. A local Python datastore supplies sample data for agents simulated within your process.

## Plans

A **plan** describes the computation and how to combine its results. A **task** is one execution of that plan.

PyTorch builders create plans for training, evaluation or collection. The script selects a datastore and calls `submit`. Kotlin plans use functions over typed records and run through the CLI.

## The lifecycle

An **iteration** is one cycle of distributed work:

1. **Preparing:** choose the state agents will receive.
2. **Federating:** agents compute with their local data and return contributions.
3. **Aggregating:** combine the contributions.
4. **Finalizing:** produce the next state, or the final result.

For training, an agent contribution usually contains updated weights and metrics. For collection, it might contain counts and sums. A local training **epoch** is one pass through an agent's training rows; an iteration may contain several local epochs.

## State terminology

The **state** is the result carried between iterations. With built-in training plans it contains model parameters, an iteration counter and metrics. Advanced plans can define their own state; see [custom callbacks](tasks/pytorch/server-callbacks.md#state-flow) for the separate agent and server roles.

`submit(..., iterations=N)` runs a fixed number of iterations. A **session** lets your Python code decide when to start each next iteration and what state to supply.

## Privacy boundary

Input datasets are read on agents. The server receives the contributions your plan produces, so design those outputs deliberately. Distributed execution alone does not guarantee that weights or statistics reveal nothing about individual records; differential privacy and secure aggregation require additional design.

## Go further

- [PyTorch guides](tasks/pytorch/README.md) — author and run a plan.
- [Glossary](glossary.md) — more terms.
- [Architecture](dev/architecture.md) and [workflows](dev/workflows.md) — service implementation.
