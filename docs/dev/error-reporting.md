# Error reporting

[IFED](../../README.md) / [Docs](../README.md) / [Dev](README.md) / Error reporting

Agents report failures to the server as a closed-enum `ErrorCategory` plus a phase tag. Reports contain only category + phase + identifiers — no free-form messages, no stack traces. The server aggregates per-iteration and per-task counts.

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

[`agent/core/.../ErrorClassifier.kt`](../../agent/core/src/main/kotlin/ErrorClassifier.kt) maps any `Throwable` to a category. The decision order:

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
does not establish OOM; without cgroup evidence, a lost worker connection remains
a sandbox failure. This also means JVM OOM exits and native/GPU allocation
failures without that evidence are not automatically classified as cgroup OOM.
The abort wire format still carries the category, phase, and identifiers only.

## Phases

Failures carry a phase tag — `FEDERATE`, `PROPOSE`, `UPLOAD`, `SUBMIT` — indicating where in the agent's per-iteration loop the error occurred. See [`assigner/api/http/.../AgentAbort.kt`](../../assigner/api/http/src/main/kotlin/AgentAbort.kt).

## Wire flow

1. **Agent side** — `AgentRuntime.recordFailure` on a per-iteration failure:
   - Calls `ErrorClassifier.classify(throwable)`.
   - Builds a single-entry `AgentAbortBatch` containing `(taskId, iterationId, agentId, phase, category)`.
   - Posts directly to `POST /assigner/v2/task:abort` via `AssignerApi.abort`.
   - Failures in the call are swallowed — error reporting must never destabilize the agent.
2. **`TaskHistory.hasFailure`** gates retries — an agent emits at most **one** report per iteration.
3. **Assigner side** — `AssignerCore.abort(batch)` fans out one `FederatedIterationWorkflow.abort(AgentAbort)` signal per entry.
4. **Iteration workflow** — accumulates each abort into its own state (capped at 1000 entries per iteration). Exposes the running aggregate via the `getAbortStats` query as `IterationErrorStats`:
   ```kotlin
   data class IterationErrorStats(
     val countsByPhase: Map<Phase, Int>,
     val countsByCategory: Map<ErrorCategory, Int>,
     val distinctAgentIds: Set<String>,
   )
   ```
5. **Once at end of `execute`**, the iteration signals its parent `FederatedTaskWorkflow.reportIterationAborts(stats)`. Mid-iteration stats are NOT propagated to the parent — consumers reading mid-flight must query the iteration workflow directly.
6. **Task workflow** — merges per-iteration stats into `TaskErrorStats` (countsByPhase, countsByCategory, distinctAgentIds across all iterations). Exposed via `getErrorStats` query and surfaced in `FederatedTaskStatus.errors`.

## CLI surfacing

`ifed task status` and `ifed task run` (including `--resume`) render category counts:

- **TUI mode** — Mordant-framed live panel ([`TaskRunningScreen`](../../tool/src/main/kotlin/TaskRunningScreen.kt)). Shows iteration progress + aggregated error counts.
- **`--plain` mode** — single-line carriage-return output plus a compact error summary at end.

## Design constraint

No exception messages, no stack traces, no string fields in the report. The closed enum is the entire vocabulary, and that is intentional — it makes server-side analytics tractable, prevents accidental PII leaks, and forces agents to upgrade `ErrorClassifier` rules deliberately.

## See also

- [Workflows](workflows.md) — `FederatedIterationWorkflow.abort` signal and `getAbortStats` query.
- [Troubleshooting](../tasks/troubleshooting.md) — task-writer-facing remediation per category.
- [Sandbox](sandbox.md) — what produces `SANDBOX_FAILURE`.
