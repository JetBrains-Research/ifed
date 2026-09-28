package org.jetbrains.ifed.assigner.api.http

import org.jetbrains.ifed.common.std.NoArg
import org.jetbrains.ifed.engine.api.common.FailureReason
import org.jetbrains.ifed.engine.api.common.ExecutionStage

/**
 * Phase tag attached to every agent error report so server-side aggregations
 * can group failures by the stage of the agent lifecycle where they occurred.
 *
 * This is inherent context (the agent always knows which stage it is in) — it is
 * orthogonal to the [ErrorCategory] taxonomy of error kinds.
 */
enum class ErrorPhase {
  FEDERATE,
  PROPOSE,
  UPLOAD,
  SUBMIT,
}

// Remote diagnostics use only closed codes and fixed catalog text.
enum class ErrorCategory {
  DATASET_UNAVAILABLE,
  ENGINE_CRASH,
  NETWORK,
  TIMEOUT,
  OUT_OF_MEMORY,
  SANDBOX_FAILURE,
  CHECKSUM_FAILED,
  INVALID_CONFIG,
  UNKNOWN,
}

@NoArg
data class AgentAbort(
  val agentId: String,
  val taskId: String,
  val iterationId: String,
  val iterationNumber: Long,
  val population: String,
  val phase: ErrorPhase,
  val category: ErrorCategory,
  val timestamp: Long,
  val reason: FailureReason?,
  val stage: ExecutionStage?,
) {
  companion object {
    /** Maximum length of the [agentId] field — enforced by the server. */
    const val AGENT_ID_MAX: Int = 128
    /** Maximum length of the [taskId] field — enforced by the server. */
    const val TASK_ID_MAX: Int = 128
    /** Maximum length of the [iterationId] field — enforced by the server. */
    const val ITERATION_ID_MAX: Int = 128
    /** Maximum length of the [population] field — enforced by the server. */
    const val POPULATION_MAX: Int = 128
    /**
     * Maximum number of distinct [iterationId]s allowed in a single HTTP batch.
     *
     * Bounds signal amplification: one HTTP POST fans out to at most this many
     * Temporal signals to distinct iteration workflows, regardless of batch size.
     */
    const val MAX_DISTINCT_ITERATIONS_PER_BATCH: Int = 20
    /** Maximum number of entries in a single HTTP batch — enforced by the server. */
    const val MAX_ENTRIES_PER_BATCH: Int = 500
  }
}

@NoArg
data class AgentAbortBatch(
  val entries: List<AgentAbort>,
)

/**
 * Aggregated error stats for a single iteration.
 *
 * [distinctAgentIds] is included so the task-level workflow can compute a
 * precise global set of failed agents via set union (rather than summing the
 * per-iteration cardinalities, which would double-count).
 */
@NoArg
data class IterationErrorStats(
  val iteration: Long,
  val totalReports: Int,
  val distinctFailedAgents: Int,
  val countsByPhase: Map<ErrorPhase, Int>,
  val countsByCategory: Map<ErrorCategory, Int>,
  val distinctAgentIds: List<String>,
  val diagnostics: List<FailureCount>?,
)

/**
 * Task-level aggregation: union of all [perIteration] stats.
 */
@NoArg
data class TaskErrorStats(
  val totalReports: Int,
  val totalFailedAgents: Int,
  val countsByPhase: Map<ErrorPhase, Int>,
  val countsByCategory: Map<ErrorCategory, Int>,
  val perIteration: List<IterationErrorStats>,
  val diagnostics: List<FailureCount>?,
)

@NoArg
data class FailureCount(
  val reason: FailureReason,
  val stage: ExecutionStage,
  val count: Int,
)

fun mergeFailureCounts(counts: List<FailureCount>): List<FailureCount> =
  counts.groupBy { it.reason to it.stage }.map { (key, values) ->
    FailureCount(key.first, key.second, values.sumOf { it.count })
  }.sortedWith(compareByDescending<FailureCount> { it.count }.thenBy { it.reason.name }.thenBy { it.stage.name })

fun FailureReason.category(): ErrorCategory? = when (this) {
  FailureReason.UNKNOWN -> null
  FailureReason.ALLOCATION_FAILED, FailureReason.WORKER_OOM_KILLED -> ErrorCategory.OUT_OF_MEMORY
  FailureReason.EXECUTION_DEADLINE_EXCEEDED -> ErrorCategory.TIMEOUT
  FailureReason.WORKER_EXIT_UNKNOWN -> ErrorCategory.ENGINE_CRASH
  FailureReason.WORKER_CONNECTION_LOST -> ErrorCategory.SANDBOX_FAILURE
  FailureReason.TOKENIZER_INTERNAL_ERROR -> ErrorCategory.UNKNOWN
  else -> ErrorCategory.INVALID_CONFIG
}
