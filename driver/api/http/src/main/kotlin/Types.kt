package org.jetbrains.ifed.driver.api.http

import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.common.std.NoArg
import org.jetbrains.ifed.dataset.api.DatasetReference
import org.jetbrains.ifed.engine.api.ComputationEngine
import org.jetbrains.ifed.population.Population
import java.time.Duration

@NoArg
data class DataAvailabilityPolicy(
  val dataset: DatasetReference,
  val minCount: Int,
)

@NoArg
data class AssignSeparationPolicy(
  val iterationDelta: Long,
)

@NoArg
data class ComputationPolicy(
  val dataAvailability: DataAvailabilityPolicy?,
  val assignSeparation: AssignSeparationPolicy?,
)

@NoArg
data class Computation(
  val engine: ComputationEngine,
  val workDir: String,
  val serverPlan: ArtifactReference,
  val agentPlan: ArtifactReference,
  val sourceCheckpoint: ArtifactReference,
  val targetCheckpoint: String,
  val heartbeatTimeout: Duration,
  val policy: ComputationPolicy,
  val datasetMap: Map<String, DatasetReference> // argName -> datasetRef
)

@NoArg
data class FederatedTask(
  val population: Population,
  val computation: Computation,
  val storage: ArtifactStorageSpec,
  val iterationCount: Long,
)

@NoArg
data class FederatedTaskStatus(
  val taskId: String,
  val result: FederatedTaskResult?,
  val error: String?,
)

fun FederatedTaskStatus.isFinished() = this.result != null || this.error != null

@NoArg
data class FederatedTaskResult(
  val targetCheckpoint: ArtifactReference,
  val storage: ArtifactStorageSpec,
)

@NoArg
data class FederatedIteration(
  val taskId: String,
  val iterationNumber: Long,
  val population: Population,
  val computation: Computation,
  val storage: ArtifactStorageSpec,
)

@NoArg
data class FederatedIterationResult(
  val targetCheckpoint: ArtifactReference,
)
