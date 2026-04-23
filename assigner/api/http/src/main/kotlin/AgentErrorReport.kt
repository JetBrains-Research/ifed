package org.jetbrains.ifed.assigner.api.http

import org.jetbrains.ifed.common.std.NoArg

/**
 * Phase tag attached to every agent error report so server-side aggregations
 * can group failures by the stage of the agent lifecycle where they occurred.
 *
 * This is inherent context (the agent always knows which stage it is in) — it is
 * NOT a taxonomy of error kinds, which stays encoded in the free-form [message].
 */
enum class ErrorPhase {
  FEDERATE,
  PROPOSE,
  UPLOAD,
  SUBMIT,
}

/**
 * A single sanitized failure reported by an agent.
 *
 * The [message] has already been redacted (paths, IPs, hex hashes) and capped at
 * 200 chars by [org.jetbrains.ifed.agent.core.ErrorSanitizer]; stack traces are
 * never included. [iterationId] is always present — round-level failures without
 * an iteration context are dropped locally by the agent.
 */
@NoArg
data class AgentErrorReport(
  val agentId: String,
  val taskId: String,
  val iterationId: String,
  val iterationNumber: Long,
  val population: String,
  val phase: ErrorPhase,
  val message: String,
  val timestamp: Long,
) {
  companion object {
    /** Maximum length of a sanitized [message] — shared by sanitizer and server validation. */
    const val MAX_MESSAGE_LENGTH: Int = 200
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
  }
}

@NoArg
data class AgentErrorReportBatch(
  val entries: List<AgentErrorReport>,
)

/**
 * Count of reports sharing a `(message, phase)` tuple. Used for top-K
 * distinct-message roll-ups in [IterationErrorStats] and [TaskErrorStats].
 */
@NoArg
data class MessageCount(
  val message: String,
  val phase: ErrorPhase,
  val count: Int,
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
  val topMessages: List<MessageCount>,
  val distinctAgentIds: List<String>,
)

/**
 * Task-level aggregation: union of all [perIteration] stats.
 *
 * [topMessages] is an approximate roll-up — messages that never made it into any
 * per-iteration top list will not appear here. That's acceptable for a stats view.
 */
@NoArg
data class TaskErrorStats(
  val totalReports: Int,
  val totalFailedAgents: Int,
  val countsByPhase: Map<ErrorPhase, Int>,
  val perIteration: List<IterationErrorStats>,
  val topMessages: List<MessageCount>,
)
