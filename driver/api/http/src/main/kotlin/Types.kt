package org.jetbrains.ifed.driver.api.http

import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.assigner.api.http.TaskErrorStats
import org.jetbrains.ifed.common.std.NoArg
import org.jetbrains.ifed.common.types.ComputationPolicy
import org.jetbrains.ifed.engine.api.common.ComputationEngine
import org.jetbrains.ifed.population.Population

@NoArg
data class Computation(
  val engine: ComputationEngine,
  val workDir: String,
  val serverPlan: ArtifactReference,
  val agentPlan: ArtifactReference,
  val sourceState: ArtifactReference?,
  val policy: ComputationPolicy,
)

@NoArg
data class FederatedTask(
  val population: Population,
  val computation: Computation,
  // Nullable: null = unbounded (interactive only); a positive count otherwise. HTTP DTOs may
  // carry field defaults for wire-compat, so an older client that omits it still deserializes.
  val iterationCount: Long? = null,
  // Interactive tasks gate every iteration on a client-submitted round input
  // (see RoundInputRequest); iterationCount is the upper bound on rounds when set.
  val interactive: Boolean = false, // why: wire-compat with older clients that omit the field
  val roundInputTimeoutSeconds: Long = 3600,
  // Optional cumulative idle budget (seconds), consumed only while waiting for round input.
  val idleDeadlineSeconds: Long? = null,
  // Finalized-round retention (days); null defaults to 7 in the workflow layer.
  val roundRetentionDays: Long? = null,
  // Client-generated task id (also the Temporal workflow id) enabling idempotent creation.
  val taskId: String? = null,
)

enum class IterationPhase {
  INIT, PREPARE, FEDERATE, AGGREGATE, FINALIZE,
}

/** Explicit lifecycle state of a federated task. Terminal states settle the task. */
enum class TaskState {
  STARTING,
  WAITING_FOR_ROUND_INPUT,
  RUNNING,
  COMPLETING,
  SUCCEEDED,
  FAILED,
  CANCELLED,
  IDLE_DEADLINE_EXCEEDED;

  fun isTerminal() = this == SUCCEEDED || this == FAILED || this == CANCELLED || this == IDLE_DEADLINE_EXCEEDED
}

@NoArg
data class TaskProgress(
  val currentIteration: Long,
  // Nullable: unbounded tasks have no known total, so progress is indeterminate.
  val totalIterations: Long?,
  val phase: IterationPhase,
  val submissionsReceived: Int,
  val submissionsExpected: Int,
  // Nullable: an unbounded task cannot compute a percentage.
  val percentage: Int?,
)

@NoArg
data class FederatedTaskStatus(
  val taskId: String,
  val result: FederatedTaskResult?,
  val error: String?,
  val taskUrl: String? = null,
  val progress: TaskProgress? = null,
  val errors: TaskErrorStats? = null,
  val cancelled: Boolean = false, // why: wire-compat with older drivers that omit the field
  val state: TaskState? = null,   // why: null for pre-lifecycle drivers/workflows
)

@NoArg
data class AbortRequest(
  val force: Boolean,
)

fun FederatedTaskStatus.isFinished() =
  this.result != null || this.error != null || this.cancelled || this.state?.isTerminal() == true

fun TaskProgress.displayLine(): String {
  val subs = if (phase == IterationPhase.FEDERATE) " [${submissionsReceived}/${submissionsExpected}]" else ""
  val total = totalIterations?.toString() ?: "∞"
  val pct = percentage?.let { " $it%" } ?: ""
  return "iteration ${currentIteration}/${total} ${phase}$subs$pct"
}

/** Reason code carried in a 4xx/410 round-submit or round-query response body. */
@NoArg
data class RoundRejection(
  // ROUND_IN_PROGRESS | ALREADY_FINALIZED | OUT_OF_ORDER | USE_INIT_ONLY_ROUND_1 |
  // EXCEEDS_ITERATION_COUNT | TASK_COMPLETED | TASK_CANCELLED | NOT_INTERACTIVE |
  // MISSING_PATH | ROUND_RESULT_EXPIRED
  val code: String,
  val message: String,
)

/** DriverCore -> DriverService signal: a submitRound update was rejected by the workflow validator. */
class RoundRejectedException(val code: String, message: String) : RuntimeException(message)

/** DriverCore -> DriverService signal: a round result exists but its retention window has elapsed. */
class RoundResultExpiredException(val iteration: Long, message: String) : RuntimeException(message)

@NoArg
data class FederatedTaskResult(
  val storage: ArtifactStorageSpec,
  val targetState: ArtifactReference,
)

@NoArg
data class FederatedIterationResult(
  val targetState: ArtifactReference,
)

/** One interactive iteration's input, referencing an uploaded artifact.
 * `useInit=true` (iteration 1 only) runs the plan's init instead; `path` and
 * `checksum` are ignored in that case. */
@NoArg
data class RoundInputRequest(
  val iteration: Long,
  val path: String,
  val checksum: String,
  val useInit: Boolean = false,
)

/** Status of one interactive iteration; `storage` + `targetState` (with read
 * access applied) are present once `ready`. `expiresAt` (epoch millis) is the
 * instant after which the result is reclaimed and a fetch returns HTTP 410, so a
 * client can plan around expiry proactively rather than only reacting to the 410. */
@NoArg
data class RoundStatusResponse(
  val iteration: Long,
  val ready: Boolean,
  val storage: ArtifactStorageSpec?,
  val targetState: ArtifactReference?,
  val expiresAt: Long? = null,
)

@NoArg
data class UploadInfo(
  val path: String,
  val uploadUri: String,
)

@NoArg
data class ArtifactUploadResponse(
  val storage: ArtifactStorageSpec,
  val uploads: Map<String, UploadInfo>,
)
