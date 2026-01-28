package org.jetbrains.ifed.driver.api.temporal

import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.common.std.NoArg
import org.jetbrains.ifed.driver.api.http.ComputationPolicy
import org.jetbrains.ifed.driver.api.http.FederatedTask
import org.jetbrains.ifed.engine.api.ComputationEngine
import org.jetbrains.ifed.population.Population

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
) {
  companion object {
    fun of(task: FederatedTask, storage: ArtifactStorageSpec) = WorkflowTask(
      task.population,
      task.computation.engine,
      task.computation.workDir,
      task.computation.serverPlan,
      task.computation.agentPlan,
      task.computation.sourceState,
      task.computation.policy,
      task.iterationCount,
      storage,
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
)
