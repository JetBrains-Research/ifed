# Temporal workflows

[IFED](../../README.md) / [Docs](../README.md) / [Dev](README.md) / Workflows

Two Temporal workflows live in `driver/`. Service: `driver/core/`.

```text
FederatedTaskWorkflow (driver)
  └── FederatedIterationWorkflow (per iteration, child workflow)
        ├── extractAgentPlan activity
        ├── prepare activity
        ├── [wait for agent proposals/submissions via signals]
        ├── aggregate activity
        └── finalize activity
```

The assigner is **not** Temporal-workflow-driven — it runs an in-process `AssignmentPoller` (in `assigner/core/`) that long-polls Temporal search attributes (`POPULATION`, `ASSIGNABLE`) on running iterations to match agents.

## `FederatedTaskWorkflow`

Interface: [`driver/api/temporal/.../FederatedTaskWorkflow.kt`](../../driver/api/temporal/src/main/kotlin/FederatedTaskWorkflow.kt). Implementation: [`driver/core/.../FederatedTaskWorkflowImpl.kt`](../../driver/core/src/main/kotlin/FederatedTaskWorkflowImpl.kt).

| Member                            | Kind          | Purpose                                               |
|-----------------------------------|---------------|-------------------------------------------------------|
| `execute(WorkflowTask)`           | `@WorkflowMethod` | Run the task: drive iterations, collect result.   |
| `getProgress()`                   | `@QueryMethod`    | Current iteration progress.                       |
| `reportIterationProgress(progress)` | `@SignalMethod` | Iteration child reports its progress.             |
| `getErrorStats()`                 | `@QueryMethod`    | Aggregated `TaskErrorStats` across iterations.    |
| `reportIterationAborts(stats)`    | `@SignalMethod`   | Iteration child reports its `IterationErrorStats` once at end. |

The `getErrorStats` query merges per-iteration stats into a `TaskErrorStats` (countsByPhase, countsByCategory, distinctAgentIds across the whole task) and is what the CLI surfaces in `task status`.

## `FederatedIterationWorkflow`

Interface: [`driver/api/temporal/.../FederatedIterationWorkflow.kt`](../../driver/api/temporal/src/main/kotlin/FederatedIterationWorkflow.kt). Implementation: [`driver/core/.../FederatedIterationWorkflowImpl.kt`](../../driver/core/src/main/kotlin/FederatedIterationWorkflowImpl.kt).

| Member                  | Kind          | Purpose                                                     |
|-------------------------|---------------|-------------------------------------------------------------|
| `execute(WorkflowIteration)` | `@WorkflowMethod` | Drive prepare → wait → aggregate → finalize.            |
| `submit(AgentSubmission)` | `@SignalMethod` | Agent reports a finished `federate` upload.               |
| `propose(AgentProposal)`  | `@SignalMethod` | Agent proposes its participation (cardinality gating).    |
| `abort(AgentAbort)`       | `@SignalMethod` | Agent reports a failure with `ErrorCategory` + phase.     |
| `agentTask()`             | `@QueryMethod`  | Returns the per-agent task descriptor for assignment.     |
| `getApproval(agentId)`    | `@QueryMethod`  | Returns `AgentProposalUpload` once approved.              |
| `getAbortStats()`         | `@QueryMethod`  | Returns the running `IterationErrorStats`.                |

The iteration accumulates each `abort` signal into its own state (capped at 1000 entries) and exposes the running aggregate via `getAbortStats`. At the end of `execute`, it signals its parent `FederatedTaskWorkflow.reportIterationAborts` exactly once. Mid-iteration stats must be read off the iteration workflow directly.

## Search attributes

Iterations register two custom search attributes on the Temporal namespace:

- `POPULATION` — the population URI declared in `task.yaml`.
- `ASSIGNABLE` — bool, true while the iteration is accepting more agents.

The assigner's `IterationSearch` issues a `ListWorkflowExecutions` query filtering on these. Search attribute names are constants in [`driver/api/temporal/.../SearchAttrs.kt`](../../driver/api/temporal/src/main/kotlin/SearchAttrs.kt).

## Activities

Activities live in `executor/core/` and are invoked from `FederatedIterationWorkflowImpl`. Each activity dispatches to an engine factory ([`engine-factories.md`](engine-factories.md)) which produces a `ServerEngine` instance for the call.

## Assigner control loop

In `assigner/core/`:

- `AgentRegistry` — bounded queue of waiting agents (cap `maxWaitingAgents = 10000`).
- `AssignmentPoller` — coroutine that periodically polls `IterationSearch` for assignable iterations and matches them against waiting agents.
- `AssignerCore` — exposes `AssignerApi` (HTTP). When an agent calls `/assigner/v2/task:assign`, it parks in the registry until the poller hands it an iteration's workflow ID.

When an agent fails, it posts a single-entry `AgentAbortBatch` to `/assigner/v2/task:abort`; the assigner fans out one `FederatedIterationWorkflow.abort(...)` signal per entry.

## See also

- [Architecture](architecture.md) — services and tree layout.
- [Error reporting](error-reporting.md) — full abort / aggregation flow.
- [Engine factories](engine-factories.md) — what activities delegate to.
