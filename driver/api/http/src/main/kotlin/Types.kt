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
  val iterationCount: Long,
  // Interactive tasks gate every iteration on a client-submitted round input
  // (see RoundInputRequest); iterationCount is the upper bound on rounds.
  val interactive: Boolean = false, // why: wire-compat with older clients that omit the field
  val roundInputTimeoutSeconds: Long = 3600,
)

enum class IterationPhase {
  INIT, PREPARE, FEDERATE, AGGREGATE, FINALIZE,
}

@NoArg
data class TaskProgress(
  val currentIteration: Long,
  val totalIterations: Long,
  val phase: IterationPhase,
  val submissionsReceived: Int,
  val submissionsExpected: Int,
  val percentage: Int,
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
)

@NoArg
data class AbortRequest(
  val force: Boolean,
)

fun FederatedTaskStatus.isFinished() = this.result != null || this.error != null || this.cancelled

fun TaskProgress.displayLine(): String {
  val subs = if (phase == IterationPhase.FEDERATE) " [${submissionsReceived}/${submissionsExpected}]" else ""
  return "iteration ${currentIteration}/${totalIterations} ${phase}$subs ${percentage}%"
}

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
 * access applied) are present once `ready`. */
@NoArg
data class RoundStatusResponse(
  val iteration: Long,
  val ready: Boolean,
  val storage: ArtifactStorageSpec?,
  val targetState: ArtifactReference?,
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
