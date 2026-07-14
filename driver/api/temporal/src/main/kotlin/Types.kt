package org.jetbrains.ifed.driver.api.temporal

import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.assigner.api.http.IterationErrorStats
import org.jetbrains.ifed.common.std.NoArg
import org.jetbrains.ifed.common.types.ComputationPolicy
import org.jetbrains.ifed.driver.api.http.FederatedTask
import org.jetbrains.ifed.driver.api.http.IterationPhase
import org.jetbrains.ifed.driver.api.http.TaskState
import org.jetbrains.ifed.engine.api.common.ComputationEngine
import org.jetbrains.ifed.population.Population
import java.time.Duration

const val DEFAULT_ROUND_RETENTION_DAYS = 7L

@NoArg
data class WorkflowTask(
  val population: Population,
  val engine: ComputationEngine,
  val workDir: String,
  val serverPlan: ArtifactReference,
  val agentPlan: ArtifactReference,
  val sourceState: ArtifactReference?,
  val policy: ComputationPolicy,
  // Nullable: null = unbounded (interactive only); positive count otherwise.
  val iterationCount: Long?,
  val storage: ArtifactStorageSpec,
  val accessTtl: Duration,
  val interactive: Boolean,
  val roundInputTimeout: Duration,
  // Optional cumulative idle budget; consumed only while waiting for round input (null = none).
  val idleDeadline: Duration?,
  // Finalized-round manifest retention window.
  val roundRetention: Duration,
  // Continue-as-new carry-over; null on the first run of a task.
  val rollover: RolloverState?,
) {
  companion object {
    fun of(task: FederatedTask, storage: ArtifactStorageSpec, accessTtl: Duration) = WorkflowTask(
      task.population,
      task.computation.engine,
      task.computation.workDir,
      task.computation.serverPlan,
      task.computation.agentPlan,
      task.computation.sourceState,
      task.computation.policy,
      task.iterationCount,
      storage,
      accessTtl,
      task.interactive,
      Duration.ofSeconds(task.roundInputTimeoutSeconds),
      task.idleDeadlineSeconds?.let { Duration.ofSeconds(it) },
      Duration.ofDays(task.roundRetentionDays ?: DEFAULT_ROUND_RETENTION_DAYS),
      rollover = null,
    )
  }
}

/** Client-submitted input for one interactive iteration. `useInit` (valid on
 * iteration 1 only) makes the workflow compute the initial state via the
 * executor's init phase instead of consuming an uploaded artifact. */
@NoArg
data class RoundInput(
  val iteration: Long,
  val path: String,
  val checksum: String,
  val useInit: Boolean,
)

/** Acknowledged interactive round submission (Temporal Update payload). */
@NoArg
data class RoundSubmission(
  val round: Long,
  val path: String,
  val checksum: String,
  val useInit: Boolean,
)

/** Ack returned by the submitRound update once accepted (state at acceptance time). */
@NoArg
data class RoundAck(
  val round: Long,
  val completedRounds: Long,
)

/** Acknowledged completion request (Temporal Update payload). */
@NoArg
data class CompleteRequest(
  // Reserved: graceful drain is always performed; gives the DTO a concrete field.
  val force: Boolean,
)

@NoArg
data class CompleteAck(
  val completedRounds: Long,
)

/** Continue-as-new carry-over. All fields serializable; no field defaults (Temporal DTO). */
@NoArg
data class RolloverState(
  val completedRounds: Long,
  val currentState: ArtifactReference?,
  val taskState: TaskState,
  val accumulatedIdleMillis: Long,
  val completeRequested: Boolean,
  val pendingRound: RoundSubmission?,
  val outstandingRound: Long?,
  // Deterministic snapshot of iteration error stats (sorted by iteration).
  val errorStats: List<IterationErrorStats>,
  val progress: IterationProgress,
)

/** Query view of one interactive iteration's finalized result. */
@NoArg
data class RoundResultInfo(
  val iteration: Long,
  val ready: Boolean,
  val path: String,
  val checksum: String,
)

@NoArg
data class WorkflowComputation(
  val engine: ComputationEngine,
  val workDir: String,
  val serverPlan: ArtifactReference,
  val agentPlan: ArtifactReference,
  val sourceState: ArtifactReference,
  val policy: ComputationPolicy,
)

@NoArg
data class WorkflowIteration(
  val taskId: String,
  val iterationNumber: Long,
  val population: Population,
  val computation: WorkflowComputation,
  val storage: ArtifactStorageSpec,
  val targetState: String,
  val accessTtl: Duration,
)

@NoArg
data class IterationProgress(
  val iteration: Long,
  val totalIterations: Long,
  val phase: IterationPhase,
  val submissionsReceived: Int,
  val submissionsExpected: Int,
)
