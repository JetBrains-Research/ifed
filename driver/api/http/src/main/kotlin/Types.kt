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
data class IterationMetrics(
  val iteration: Long,
  val metrics: Map<String, Double>,
)

@NoArg
data class TaskMetrics(
  val perIteration: List<IterationMetrics>,
)

@NoArg
data class FederatedTaskStatus(
  val taskId: String,
  val result: FederatedTaskResult?,
  val error: String?,
  val taskUrl: String? = null,
  val progress: TaskProgress? = null,
  val errors: TaskErrorStats? = null,
  val metrics: TaskMetrics = TaskMetrics(emptyList()),
)

fun FederatedTaskStatus.isFinished() = this.result != null || this.error != null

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
  val metrics: Map<String, Double>,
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
