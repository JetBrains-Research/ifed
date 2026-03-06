package org.jetbrains.ifed.driver.api.http

import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.common.std.NoArg
import org.jetbrains.ifed.engine.api.common.ComputationEngine
import org.jetbrains.ifed.population.Population

@NoArg
data class DataAvailabilityPolicy(
  val dataset: String,
  val version: String?,
  val minCount: Int,
  val fields: Map<String, String>,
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

@NoArg
data class FederatedTaskStatus(
  val taskId: String,
  val result: FederatedTaskResult?,
  val error: String?,
  val taskUrl: String? = null,
)

fun FederatedTaskStatus.isFinished() = this.result != null || this.error != null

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
