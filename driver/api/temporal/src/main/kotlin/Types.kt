package org.jetbrains.ifed.driver.api.temporal

import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.common.std.NoArg
import org.jetbrains.ifed.common.types.ComputationPolicy
import org.jetbrains.ifed.common.types.MetricsSpec
import org.jetbrains.ifed.driver.api.http.FederatedTask
import org.jetbrains.ifed.driver.api.http.IterationPhase
import org.jetbrains.ifed.engine.api.common.ComputationEngine
import org.jetbrains.ifed.population.Population
import java.time.Duration

@NoArg
data class WorkflowTask(
  val population: Population,
  val engine: ComputationEngine,
  val workDir: String,
  val serverPlan: ArtifactReference,
  val agentPlan: ArtifactReference,
  val sourceState: ArtifactReference?,
  val policy: ComputationPolicy,
  val iterationCount: Long,
  val storage: ArtifactStorageSpec,
  val accessTtl: Duration,
  val metrics: MetricsSpec?,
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
      task.metrics,
    )
  }
}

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
  val metrics: MetricsSpec?,
)

@NoArg
data class IterationProgress(
  val iteration: Long,
  val totalIterations: Long,
  val phase: IterationPhase,
  val submissionsReceived: Int,
  val submissionsExpected: Int,
)

@NoArg
data class IterationRecord(
  val iterationNumber: Long,
  val sourceChecksum: String, // from the accepted spec, so a caller can tell whose spec ran
  val targetState: ArtifactReference?, // null = still running, or failed
  val error: String?, // null = not failed
)

fun IterationRecord.isFinished() = targetState != null || error != null

@NoArg
data class IterationCursor(
  val requestedIteration: Long,
  val completedIteration: Long,
  val latest: IterationRecord?, // null before the first iteration
)

@NoArg
data class TaskAttachmentSnapshot(
  val engine: ComputationEngine,
  val iterationCount: Long,
  val currentState: ArtifactReference?,
  val requestedIteration: Long,
  val completedIteration: Long,
  val iteration: IterationRecord?,
)
