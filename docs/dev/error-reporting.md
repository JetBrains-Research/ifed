# Error reporting

[IFED](../../README.md) / [Docs](../README.md) / [Dev](README.md) / Error reporting

Agents report failures using closed category, phase, reason, and execution-stage codes plus task/agent identifiers. Reports contain no exception text or stack traces. The server aggregates category counts and `(reason, stage)` counts per iteration and task; CLI and Python SDK render descriptions and recovery hints from a fixed catalog.

## Categories

`ErrorCategory` is a closed Kotlin enum in [`assigner/api/http/.../AgentAbort.kt`](../../assigner/api/http/src/main/kotlin/AgentAbort.kt):

```kotlin
enum class ErrorCategory {
  DATASET_UNAVAILABLE, ENGINE_CRASH, NETWORK, TIMEOUT, OUT_OF_MEMORY,
  SANDBOX_FAILURE, CHECKSUM_FAILED, INVALID_CONFIG, UNKNOWN
}
```

Categories are mutually exclusive. `UNKNOWN` is the fallback when no rule fires.

## Classification: `ErrorClassifier`

[`agent/core/.../ErrorClassifier.kt`](../../agent/core/src/main/kotlin/ErrorClassifier.kt) maps any `Throwable` to a category. Typed `DiagnosedFailure` details take precedence; their reason determines the category. For other exceptions, the decision order:

1. `OutOfMemoryError` or `WorkerMemoryLimitException` backed by an increased worker cgroup `oom_kill` counter → `OUT_OF_MEMORY`.
2. Timeouts (`TimeoutException`, `kotlinx.coroutines.TimeoutCancellationException`, gRPC `DEADLINE_EXCEEDED` by message substring) → `TIMEOUT`.
3. `ChecksumMismatchException` (matched by simple class name to avoid module dependency on `artifactStorage:factory`) → `CHECKSUM_FAILED`.
4. Sandbox / worker failures (gRPC `StatusException` / `StatusRuntimeException` not deadline-exceeded; `IllegalStateException` with `"All workers are dead"`, `"Worker not started"`, etc.) → `SANDBOX_FAILURE`.
5. `IllegalStateException("No versions for ...")` → `DATASET_UNAVAILABLE`.
6. `IllegalArgumentException` (covers `require(...)` guards) → `INVALID_CONFIG`.
7. `IOException`, `SecurityException` (SSRF block), `AssignerClientException` → `NETWORK`.
8. Otherwise → `UNKNOWN`.

The classifier unwraps one level of known marker wrappers (e.g., `AgentRuntime.UploadFailedException`) before deciding, so the report reflects the real cause.

Dataset preflight rejections (`MaterializationLimitException` and
`DatasetSizeLimitException`) classify as `INVALID_CONFIG`, including across the
sandbox boundary. Their fixed descriptions contain no field names, values, or
paths. They are controlled rejections, not evidence of memory exhaustion.

Workers exit on JVM heap exhaustion. Linux worker cgroups use `memory.oom.group=1`
so an OOM kill terminates the worker group. The pool captures the OOM counter
before cleanup and recycles the worker after an RPC failure. Exit code 137 alone
does not establish OOM; without cgroup evidence, a confirmed dead worker has reason `WORKER_EXIT_UNKNOWN`.
A lost connection while the process is still alive has reason `WORKER_CONNECTION_LOST`.
Native `std::bad_alloc`, libtorch's typed `OutOfMemoryError`, and caught JVM
`OutOfMemoryError` report `ALLOCATION_FAILED`; they do not claim a cgroup kill or
identify CPU versus GPU memory without evidence. The pool recycles these workers.
An abrupt JVM/native exit without confirmed allocation or cgroup evidence stays unknown.

## Reasons and execution stages

The catalog lives in [`ExecutionFailure.kt`](../../engine/api/common/src/main/kotlin/ExecutionFailure.kt).
A parity test checks the Python catalog against it. For example:

```text
SOURCE_ROW_COUNT_MISMATCH: 2 — Source outputs have inconsistent row counts.
  Last confirmed stage: Source preparation. Ensure all source outputs describe the same records.
```

Native validation records a reason code before throwing, so TorchScript exception
wrapping cannot replace it with arbitrary plan text. Each training call resets
its reason. JNI returns only the reason; native stage callbacks update the worker.
The Python ABI exposes the last reason and stage, and the SDK raises
`ifed.AgentExecutionError` with fixed `description` and `hint` properties.

Agent federation uses `ExecuteTracked`, a gRPC stream carrying stage events and
one final response. The parent retains the last received stage if the connection
fails. Stage events are bounded and may lag execution under backpressure; the
reported stage is the last confirmed observation, not a claim about the exact
instruction that crashed. Successful calls reset the tracker on the next request.
Cancellation propagates without producing an abort. Server commands retain the
existing unary RPC.

Stages cover plan/model/state loading, dataset preparation/loading, source
preparation, federation, training, evaluation, and output serialization. Unknown
exceptions retain an unknown reason. Neither exception messages nor stdout are
parsed to assign a detailed cause. Remote reports omit private dataset/field names,
values, row counts, tensor shapes, paths, URLs, and machine measurements.

## Phases

Failures carry a phase tag — `FEDERATE`, `PROPOSE`, `UPLOAD`, `SUBMIT` — indicating where in the agent's per-iteration loop the error occurred. See [`assigner/api/http/.../AgentAbort.kt`](../../assigner/api/http/src/main/kotlin/AgentAbort.kt).

## Wire flow

1. **Agent side** — `AgentRuntime.recordFailure` on a per-iteration failure:
   - Calls `ErrorClassifier.classify(throwable)`.
   - Builds a single-entry `AgentAbortBatch` containing `(taskId, iterationId, agentId, phase, category, reason, stage)`.
   - Posts directly to `POST /assigner/v2/task:abort` via `AssignerApi.abort`.
   - Failures in the call are swallowed — error reporting must never destabilize the agent.
2. **`TaskHistory.hasFailure`** gates retries — an agent emits at most **one** report per iteration.
3. **Assigner side** — `AssignerCore.abort(batch)` fans out one `FederatedIterationWorkflow.abort(AgentAbort)` signal per entry.
4. **Iteration workflow** — accumulates each abort into its own state (capped at 1000 entries per iteration). Exposes the running aggregate via the `getAbortStats` query as `IterationErrorStats`:
   ```kotlin
   data class IterationErrorStats(
     val countsByPhase: Map<Phase, Int>,
     val countsByCategory: Map<ErrorCategory, Int>,
     val distinctAgentIds: List<String>,
     val diagnostics: List<FailureCount>?, // reason, stage, count
   )
   ```
5. The iteration signals its parent `FederatedTaskWorkflow.reportIterationAborts(stats)` during execution, with throttling, and sends the final aggregate when execution ends.
6. **Task workflow** — merges per-iteration stats into `TaskErrorStats` (countsByPhase, countsByCategory, distinctAgentIds across all iterations). Exposed via `getErrorStats` query and surfaced in `FederatedTaskStatus.errors`.

## CLI surfacing

`ifed task status` and `ifed task run` (including `--resume`) render category counts plus reason descriptions, last confirmed stages, and recovery hints. The Python SDK shows the same details in notebook, terminal, and plain progress output:

- **TUI mode** — Mordant-framed live panel ([`TaskRunningScreen`](../../tool/src/main/kotlin/TaskRunningScreen.kt)). Shows iteration progress + aggregated error counts.
- **`--plain` mode** — single-line carriage-return output plus a compact error summary at end.

## Design constraint

Only closed diagnostic codes cross the failure-report boundary; descriptions and hints are resolved locally. Unknown codes from a worker become `UNKNOWN`. The abort HTTP endpoint rejects unknown/numeric enum values, missing required fields, extra fields, and inconsistent reason/category pairs with fixed responses. Reports remain bounded by body, batch, and identifier limits.

Existing shared logs are a separate surface and are not attached to failure reports.
Historical Temporal aborts without reason/stage remain readable as unknown; new HTTP reports require both fields.
Delivery remains one best-effort abort call; durable delivery and restart deduplication
are separate work.

## See also

- [Workflows](workflows.md) — `FederatedIterationWorkflow.abort` signal and `getAbortStats` query.
- [Troubleshooting](../tasks/troubleshooting.md) — task-writer-facing remediation per category.
- [Sandbox](sandbox.md) — what produces `SANDBOX_FAILURE`.
