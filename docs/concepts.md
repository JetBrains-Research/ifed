# Concepts

[IFED](../README.md) / [Docs](README.md) / Concepts

This page is the conceptual on-ramp. It covers the lifecycle every federated task follows, the vocabulary the rest of the docs use, and the privacy contract IFED enforces. Engine-agnostic — the same ideas apply to PyTorch and Kotlin plans.

Read this before either track ([tasks](tasks/README.md) or [dev](dev/README.md)).

## Why federated computation

When data lives on user devices, in regulated stores, or behind privacy policies, you cannot collect it into one place to train on. Federated computation flips the problem: the model travels to the data. Each agent runs a local computation against its private dataset and sends back only the result — gradients, weights, or statistics. The server combines those results, updates the global model, and ships the next version back.

The idea is simple. The orchestration is not: scheduling rounds, picking participating agents, fanning out, collecting in, recovering from failures, shipping the final result. **That orchestration is what IFED provides.**

## The lifecycle

Every IFED task is a sequence of **iterations**. Each iteration walks four phases in order:

<img src="images/dataflow.jpg" alt="Iteration dataflow" width="700">

1. **Prepare** — the server splits the global `ServerState` into a per-agent `AgentState` (the part shipped out) and an `InterState` (the part the server keeps for this round, e.g., LR schedules, frozen reference weights).
2. **Federate** — selected agents receive `AgentState`, run the local computation against their private datasets, and ship a new `AgentState` back. **Datasets never leave the agent.** This is the privacy boundary.
3. **Aggregate** — the server combines all returned `AgentState`s into one `AggrState`. The default recipe is FedAvg (sample-weighted average of weights); you can write any aggregation.
4. **Finalize** — the server merges `AggrState` and `InterState` into the next iteration's `ServerState`. If this was the last iteration, that state is the task result.

The first iteration's `ServerState` comes from `init()`, which runs in the directory the plan reads from — `--input`, `task.yaml`'s `init:`, or the plan directory. Each subsequent iteration's input is the previous iteration's output.

The phases look linear and are linear in the code, but in practice many things happen concurrently: agents work in parallel during `federate`, multiple iterations can have agents in different phases, and the assigner is matching new agents to running iterations the entire time.

## Why four phases

`prepare` is separate from `init` because not every piece of state should travel: a frozen reference model, a learning-rate schedule, or a privacy budget stays on the server. `InterState` captures that.

`aggregate` and `finalize` are separate because aggregation is the parallelizable fan-in step (combining many agent outputs), whereas finalization is single-server (turning the aggregate into the next iteration's state). Future versions can parallelize aggregation across multiple aggregators without touching `finalize`.

## State terminology

Four state types, one per phase. They appear throughout the docs and the code:

| Term          | Lives where             | Purpose                                                                                        |
|---------------|-------------------------|------------------------------------------------------------------------------------------------|
| `ServerState` | server                  | The global state. Persists between iterations; is the running task result.                     |
| `AgentState`  | server → agent → server | Sent to each agent, mutated locally during `federate`, sent back. The crossover state.         |
| `InterState`  | server only             | Server-side scratch carried from `prepare` to `finalize` (LR schedules, frozen reference weights). |
| `AggrState`   | server only             | Output of `aggregate`. Consumed by `finalize`.                                                 |

For PyTorch plans these are `NamedTuple`s. For Kotlin plans they are `data class`es. The names are not magic — IFED does not require literally `ServerState` as a class name. What matters is the role each piece plays.

## Plans

A **plan** is the program. It defines the per-task callbacks (`init`, `prepare`, `aggregate`, `finalize`) and the local computation each agent runs. Two engines:

- **PyTorch** (`plan.py`) — a single `FederatedModel` subclass plus server-side Python callbacks. The model compiles to TorchScript and runs in a sandboxed C++ libtorch loop on the agent. See [PyTorch plans](tasks/pytorch/README.md).
- **Kotlin** (`Plan.kt`) — top-level functions and `data class`es. Pure JVM. See [Kotlin plans](tasks/kotlin/README.md).

The plan is compiled when the task is created and shipped to agents via artifact storage. Agents fetch on demand and discard when the task completes.

## Privacy boundary

IFED's contract is the boundary at step 2: **data stays on the agent**. The server only sees the `AgentState` returned from `federate` — usually weights or gradients, never raw records.

That contract is necessary but not sufficient for every threat model. Differential privacy, secure aggregation, homomorphic encryption — the platform does not bundle these. The plan author owns the cryptographic guarantees; IFED owns the orchestration.

## Where to go next

- **Task writer:** [tasks/README.md](tasks/README.md). Walks to a hello-world plan.
- **Platform developer:** [dev/README.md](dev/README.md). Shows how each phase is implemented.
- **See real plans first:** [examples](examples/README.md).
- **Survey what IFED can do:** [feature index in the root README](../README.md#features).

## See also

- [Glossary](glossary.md) — short definitions for the recurring terms.
- [Architecture](dev/architecture.md) — services that implement this lifecycle.
- [Workflows](dev/workflows.md) — how Temporal drives the cycle under the hood.
