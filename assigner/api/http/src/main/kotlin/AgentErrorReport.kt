package org.jetbrains.ifed.assigner.api.http

import org.jetbrains.ifed.common.std.NoArg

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

/**
 * Closed taxonomy of agent failure kinds. Populated by the agent's `ErrorClassifier`
 * which inspects the thrown `Throwable` and returns the single best-matching category.
 *
 * The agent only ever transmits [ErrorCategory] (plus [ErrorPhase] + identifiers);
 * free-form exception messages are NEVER serialized or shipped to the server to avoid
 * leaking paths, hostnames, credentials or other PII.
 */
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

/**
 * A single failure reported by an agent.
 *
 * Only a closed [category] enum is transmitted — no free-form message, no stack trace.
 * [iterationId] is always present — round-level failures without an iteration context
 * are dropped locally by the agent.
 */
@NoArg
data class AgentErrorReport(
  val agentId: String,
  val taskId: String,
  val iterationId: String,
  val iterationNumber: Long,
  val population: String,
  val phase: ErrorPhase,
  val category: ErrorCategory,
  val timestamp: Long,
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
data class AgentErrorReportBatch(
  val entries: List<AgentErrorReport>,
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
)
