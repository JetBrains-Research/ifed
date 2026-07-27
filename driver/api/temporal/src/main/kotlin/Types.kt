package org.jetbrains.ifed.driver.api.temporal

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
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

// ignoreUnknown: removing a field must stay replay-safe for histories that still carry it.
@NoArg
@JsonIgnoreProperties(ignoreUnknown = true)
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
    fun of(task: FederatedTask, storage: ArtifactStorageSpec, accessTtl: Duration, workDir: String) = WorkflowTask(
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
    )
  }
}

@NoArg
@JsonIgnoreProperties(ignoreUnknown = true)
data class WorkflowComputation(
  val engine: ComputationEngine,
  val workDir: String,
  val serverPlan: ArtifactReference,
  val agentPlan: ArtifactReference,
  val sourceState: ArtifactReference,
  val policy: ComputationPolicy,
)

@NoArg
@JsonIgnoreProperties(ignoreUnknown = true)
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
@JsonIgnoreProperties(ignoreUnknown = true)
data class IterationProgress(
  val iteration: Long,
  val totalIterations: Long,
  val phase: IterationPhase,
  val submissionsReceived: Int,
  val submissionsExpected: Int,
)
