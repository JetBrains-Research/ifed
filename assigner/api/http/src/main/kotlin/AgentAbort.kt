package org.jetbrains.ifed.assigner.api.http

import org.jetbrains.ifed.common.std.NoArg
import org.jetbrains.ifed.engine.api.common.*
import org.jetbrains.ifed.engine.api.common.ExecutionStage

/**
 * Phase tag attached to every agent error report so server-side aggregations
 * can group failures by the stage of the agent lifecycle where they occurred.
 *
 * This is inherent context (the agent always knows which stage it is in) — it is
 * orthogonal to the [ErrorCategory] taxonomy of error kinds.
 */
enum class ErrorPhase {
  DOWNLOAD,
  FEDERATE,
  PROPOSE,
  UPLOAD,
  SUBMIT,
}

// Remote diagnostics use only closed codes and fixed catalog text.
enum class ErrorCategory {
  ARTIFACT_STORAGE,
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
  val context: FailureContext?,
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
  val warnings: List<WarningCount>?,
) {
  constructor(iteration: Long, totalReports: Int, distinctFailedAgents: Int, countsByPhase: Map<ErrorPhase, Int>,
              countsByCategory: Map<ErrorCategory, Int>, distinctAgentIds: List<String>, diagnostics: List<FailureCount>?) :
    this(iteration, totalReports, distinctFailedAgents, countsByPhase, countsByCategory, distinctAgentIds, diagnostics, null)
}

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
data class FailureExample(val fields: List<FieldObservation>, val count: Int)

@NoArg
data class FailureCount(
  val reason: FailureReason,
  val stage: ExecutionStage,
  val count: Int,
  val location: SourceLocation?,
  val fields: List<DiagnosticField>?,
  val examples: List<FailureExample>?,
  val otherCount: Int?,
  val overflow: Boolean?,
  val retriesExhausted: Boolean?,
) {
  constructor(reason: FailureReason, stage: ExecutionStage, count: Int, location: SourceLocation?,
              fields: List<DiagnosticField>?, examples: List<FailureExample>?, otherCount: Int?, overflow: Boolean?) :
    this(reason, stage, count, location, fields, examples, otherCount, overflow, null)
  constructor(reason: FailureReason, stage: ExecutionStage, count: Int) :
    this(reason, stage, count, null, emptyList(), emptyList(), count, false)

  companion object {
    const val MAX_GROUPS = 64
    const val MAX_EXAMPLES = 3

    fun report(reason: FailureReason, stage: ExecutionStage, context: FailureContext?): FailureCount {
      val safe = context?.takeIf { it.valid() }?.canonical()
      val observations = safe?.fields.orEmpty()
      return FailureCount(reason, stage, 1, safe?.location, observations.map { it.field },
        if (observations.isEmpty()) emptyList() else listOf(FailureExample(observations, 1)),
        if (observations.isEmpty()) 1 else 0, false, safe?.retriesExhausted)
    }
  }
}

private data class FailureGroupKey(
  val reason: FailureReason,
  val stage: ExecutionStage,
  val location: SourceLocation?,
  val fields: List<DiagnosticField>,
  val retriesExhausted: Boolean,
) {
  fun order(): String = listOf(reason.name, stage.name, location?.file.orEmpty(), location?.function.orEmpty(),
    location?.line?.toString().orEmpty(), fields.joinToString("|") { it.key() }, retriesExhausted.toString()).joinToString(";")
}

fun mergeFailureCounts(counts: List<FailureCount>): List<FailureCount> {
  var overflow = counts.filter { it.overflow == true }.sumOf { it.count }
  val groups = counts.filter { it.overflow != true }.groupBy {
    FailureGroupKey(it.reason, it.stage, it.location, it.fields.orEmpty().sortedBy { field -> field.key() },
      it.retriesExhausted == true)
  }.entries.sortedBy { it.key.order() }
  overflow += groups.drop(FailureCount.MAX_GROUPS).sumOf { entry -> entry.value.sumOf { it.count } }
  val retained = groups.take(FailureCount.MAX_GROUPS).map { (key, values) ->
    val total = values.sumOf { it.count }
    // Keeping the smallest keys makes merging pruned summaries associative and their retained counts exact.
    val examples = values.flatMap { it.examples.orEmpty() }.groupBy { it.fields.sortedBy { field -> field.field.key() } }
      .entries.sortedBy { encodeFailureContext(FailureContext(null, it.key)) }.take(FailureCount.MAX_EXAMPLES)
      .map { FailureExample(it.key, it.value.sumOf { example -> example.count }) }
    FailureCount(key.reason, key.stage, total, key.location, key.fields, examples,
      total - examples.sumOf { it.count }, false, true.takeIf { key.retriesExhausted })
  }.sortedWith(compareByDescending<FailureCount> { it.count }.thenBy { it.reason.name }.thenBy { it.stage.name })
  return if (overflow == 0) retained else retained +
    FailureCount(FailureReason.UNKNOWN, ExecutionStage.UNKNOWN, overflow, null, emptyList(), emptyList(), overflow, true)
}

fun FailureReason.category(): ErrorCategory? = when (this) {
  FailureReason.ARTIFACT_CONNECTION_FAILED, FailureReason.ARTIFACT_STORAGE_UNAVAILABLE,
  FailureReason.ARTIFACT_RATE_LIMITED -> ErrorCategory.NETWORK
  FailureReason.ARTIFACT_TIMEOUT -> ErrorCategory.TIMEOUT
  FailureReason.ARTIFACT_CHECKSUM_MISMATCH -> ErrorCategory.CHECKSUM_FAILED
  FailureReason.ARTIFACT_LOCAL_IO_FAILED, FailureReason.ARTIFACT_TRANSFER_FAILED,
  FailureReason.ARTIFACT_ACCESS_DENIED, FailureReason.ARTIFACT_NOT_FOUND -> ErrorCategory.ARTIFACT_STORAGE
  FailureReason.UNKNOWN -> null
  FailureReason.ALLOCATION_FAILED, FailureReason.WORKER_OOM_KILLED -> ErrorCategory.OUT_OF_MEMORY
  FailureReason.EXECUTION_DEADLINE_EXCEEDED -> ErrorCategory.TIMEOUT
  FailureReason.WORKER_EXIT_UNKNOWN -> ErrorCategory.ENGINE_CRASH
  FailureReason.WORKER_CONNECTION_LOST -> ErrorCategory.SANDBOX_FAILURE
  FailureReason.TOKENIZER_INTERNAL_ERROR -> ErrorCategory.UNKNOWN
  else -> ErrorCategory.INVALID_CONFIG
}
