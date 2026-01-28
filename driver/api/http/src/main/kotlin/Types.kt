package org.jetbrains.ifed.driver.api.http

import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.common.std.NoArg
import org.jetbrains.ifed.engine.api.ComputationEngine
import org.jetbrains.ifed.population.Population

@NoArg
data class DataAvailabilityPolicy(
  val dataset: String,
  val minCount: Int,
)

@NoArg
data class AssignSeparationPolicy(
  val iterationDelta: Long,
)

@NoArg
data class ComputationPolicy(
  val dataAvailability: List<DataAvailabilityPolicy>,
  val assignSeparation: AssignSeparationPolicy,
)

// todo: make DriverComputation with appropriate fields, this goes to temporal
@NoArg
data class Computation(
  val engine: ComputationEngine,
  val workDir: String,
  val serverPlan: ArtifactReference,
  val agentPlan: ArtifactReference,
  val sourceState: ArtifactReference, // todo: make it nullable
  val targetState: String,            // todo: remove from api, path defined automatically
  val policy: ComputationPolicy,
)

@NoArg
data class FederatedTask(
  val population: Population,
  val computation: Computation,
  val iterationCount: Long,
  val storage: ArtifactStorageSpec? = null,
)

@NoArg
data class FederatedTaskStatus(
  val taskId: String,
  val result: FederatedTaskResult?,
  val error: String?,
  val taskUrl: String? = null,
)

fun FederatedTaskStatus.isFinished() = this.result != null || this.error != null

// todo: split types: driver api and workflow api
@NoArg
data class FederatedTaskResult(
  val storage: ArtifactStorageSpec,
  val targetState: ArtifactReference,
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
