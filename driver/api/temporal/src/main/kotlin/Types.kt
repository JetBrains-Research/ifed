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
  val clientTaskId: String, // bare client id; the scoped workflow id must never leak into derived logical ids
) {
  companion object {
    fun of(task: FederatedTask, storage: ArtifactStorageSpec, accessTtl: Duration, workDir: String, clientTaskId: String) = WorkflowTask(
      task.population,
      task.computation.engine,
      workDir,
      task.computation.serverPlan,
      task.computation.agentPlan,
      task.computation.sourceState,
      task.computation.policy,
      task.iterationCount,
      storage,
      accessTtl,
      task.metrics,
      clientTaskId,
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
