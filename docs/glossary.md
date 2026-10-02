# Glossary

[IFED](../README.md) / [Docs](README.md) / Glossary

Terms are listed in roughly conceptual order, not alphabetical.

## Task and lifecycle

**Federated task** — One execution of a plan over selected agents. PyTorch scripts configure it with builders/datastores; Kotlin CLI tasks use `task.yaml`. A task produces state across iterations.

**Iteration** — One pass of the prepare → federate → aggregate → finalize cycle. A task runs `iterations` of these (default 2). See [concepts](concepts.md).

**Plan** — The computation to execute. PyTorch builders combine a network or map/reduce functions into an explicit `Plan`; Kotlin uses top-level functions and data classes.

**Population** — A namespace identifier used to scope agent assignment, e.g. `/jetbrains/nightly/intellij_idea`. Defaults to `/`. Set in a Python `FederatedDatastore` or Kotlin `task.yaml`. The assigner only matches agents whose population matches.

**Cardinality** — The number of agents to pick per iteration. Set in a Python `FederatedDatastore` or Kotlin `task.yaml`.

**FedAvg** — Federated Averaging. The canonical aggregation strategy: each agent computes a local model update on its private data, then the server averages the updates (typically weighted by sample count) into a single global model. The default [training builder strategy](tasks/pytorch/federate-config.md#aggregation).

## Roles

**Agent** — A process holding a private dataset that connects to the server, gets assigned to iterations, runs `federate` locally, and returns the updated `AgentState`.

**Server** — Conceptually the trusted aggregator. In IFED this is the cluster of `driver`, `assigner`, `executor`, and `artifactStorage` services.

**Driver** — Service that owns the task and iteration Temporal workflows. Starts a task, drives it through iterations, reports results.

**Assigner** — Service that matches agents to iterations. Runs an in-process `AssignmentPoller` + `AgentRegistry` — there is no per-agent Temporal workflow. See [workflows](dev/workflows.md).

**Executor** — Service that runs the engine activities (`init`, `prepare`, `aggregate`, `finalize`).

**Tool** — The `ifed` CLI. Used to create, run, monitor, and inspect tasks.

## State

**`ServerState`** — The persistent global state at the start of an iteration. Output of `init` (first iteration) or `finalize` (subsequent).

**`AgentState`** — The slice of state shipped to each agent and returned after local computation.

**`InterState`** — Server-side scratch state carried from `prepare` to `finalize`, never sent to agents.

**`AggrState`** — Output of `aggregate`. Consumed by `finalize`.

## Engine

**Engine** — A backend that executes the plan. IFED has two: `KOTLIN`, `PYTORCH`. The engine type is recorded in the task's `type` marker file.

**Engine factory** — A strategy for spawning engine instances: `Inproc` runs them in-process; `Sandbox` spawns isolated worker processes. See [engine factories](dev/engine-factories.md).

**Sandbox** — The isolated worker-process pool used by `SandboxServerEngineFactory`. See [sandbox](dev/sandbox.md).

## Versioning and matching

**Version** (agent) — Semver-style identifier (`252.892.409`). Set in datastore/task settings to filter eligible agents (`*` = any, exact, or `lo..hi` range).

**Version** (dataset) — A snapshot identifier of a stored dataset. When omitted, the agent picks any version whose schema matches the plan's record class.

**Schema** — The (field name → type) mapping of a dataset. Computed automatically from the record class fields.

## Storage

**Artifact storage** — Where plans, agent states, and inter states are persisted. Three backends: `Gcs`, `Fs`, `Http` (signed URLs). See [artifact storage](dev/artifact-storage.md).

**Datastore** — Local on-agent storage of typed datasets. Backed by Chronicle Queue under `agent.dataset<T>()`. See [agent SDK](dev/agent-sdk.md).

## Workflows

**`FederatedTaskWorkflow`** — Top-level Temporal workflow per task. Owns iteration loop.

**`FederatedIterationWorkflow`** — Per-iteration Temporal workflow. Drives prepare → wait for proposals/submissions → aggregate → finalize.

**`AssignmentPoller`** — In-process component on the assigner that polls Temporal for iteration workflows whose search attributes match a connected agent (`POPULATION`, `ASSIGNABLE`). The assigner does **not** run a per-agent Temporal workflow. See [workflows](dev/workflows.md).

**`AgentRegistry`** — In-process component on the assigner that tracks connected agents and their populations. Read by `AssignmentPoller` to drive matching.

## Errors

**`ErrorCategory`** — Closed enum used for error reporting (`ARTIFACT_STORAGE`, `DATASET_UNAVAILABLE`, `ENGINE_CRASH`, `NETWORK`, `TIMEOUT`, `OUT_OF_MEMORY`, `SANDBOX_FAILURE`, `CHECKSUM_FAILED`, `INVALID_CONFIG`, `UNKNOWN`). See [error reporting](dev/error-reporting.md) and [troubleshooting](tasks/troubleshooting.md).

**Phase** — Where the failure occurred: `DOWNLOAD`, `FEDERATE`, `PROPOSE`, `UPLOAD`, `SUBMIT`.

## See also

- [Concepts](concepts.md) — narrative overview.
- [Architecture](dev/architecture.md) — service-level view.
