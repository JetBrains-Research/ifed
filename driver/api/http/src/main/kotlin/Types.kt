package org.jetbrains.ifed.driver.api.http

import org.jetbrains.ifed.assigner.api.http.WarningCount
import org.jetbrains.ifed.assigner.api.http.mergeWarningCounts

import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.assigner.api.http.TaskErrorStats
import org.jetbrains.ifed.common.std.NoArg
import org.jetbrains.ifed.common.types.ComputationPolicy
import org.jetbrains.ifed.common.types.MetricsSpec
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
  val metrics: MetricsSpec? = null,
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
  val metricsUrl: String? = null,
  val progress: TaskProgress? = null,
  val errors: TaskErrorStats? = null,
  val cancelled: Boolean = false, // why: wire-compat with older drivers that omit the field
  val iteration: FederatedIterationStatus? = null,
) {
  val warnings: List<WarningCount>
    get() = mergeWarningCounts(errors?.perIteration.orEmpty().flatMap { it.warnings.orEmpty() })
}

@NoArg
data class FederatedIterationSpec(
  val afterIteration: Long, // compare-and-set precondition; 0 creates iteration 1
  val sourceState: ArtifactReference,
  val cardinality: Int? = null, // null = the task's cardinality
)

@NoArg
data class FederatedIterationStatus(
  val iterationNumber: Long,
  val storage: ArtifactStorageSpec,
  val sourceChecksum: String, // checksum of the accepted spec's sourceState; "" before the iteration is recorded
  val targetState: ArtifactReference? = null, // set iff this iteration completed successfully
  val error: String? = null, // set iff this iteration failed
  val targetReference: ArtifactReference? = null,
)

@NoArg
data class FederatedTaskAttachment(
  val taskId: String,
  val engine: ComputationEngine,
  val iterationCount: Long,
  val storage: ArtifactStorageSpec,
  val currentStatePath: String?,
  val currentState: ArtifactReference?,
  val requestedIteration: Long,
  val completedIteration: Long,
  val iteration: FederatedIterationStatus?,
)

fun FederatedIterationStatus.isFinished() = targetState != null || error != null

class IterationConflictException(message: String) : RuntimeException(message)

@NoArg
data class AbortRequest(
  val force: Boolean,
)

@NoArg
data class FinishRequest(
  val afterIteration: Long,
)

fun FederatedTaskStatus.isFinished() = this.result != null || this.error != null || this.cancelled

fun TaskProgress.displayLine(): String {
  val subs = if (phase == IterationPhase.FEDERATE) " [${submissionsReceived}/${submissionsExpected}]" else ""
  val total = if (totalIterations <= 0) "?" else totalIterations.toString()
  return "iteration ${currentIteration}/$total ${phase}$subs ${percentage}%"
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
