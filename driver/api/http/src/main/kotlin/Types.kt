package org.jetbrains.ifed.driver.api.http

import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.common.std.NoArg
import org.jetbrains.ifed.engine.api.ComputationEngine
import java.time.Duration

// todo: split on temporal / http for every api
@NoArg
data class VersionRange(
  val min: Version,
  val max: Version,
) {
  companion object {
    fun of(min: String, max: String? = null) = VersionRange(
      min = Version.parse(min),
      max = Version.parse(max ?: min)
    )
  }
}

@NoArg
data class Version(
  val major: Int,
  val minor: Int,
  val patch: Int,
) : Comparable<Version> {
  override fun compareTo(other: Version): Int = compareValuesBy(
    this, other, { it.major }, { it.minor }, { it.patch }
  )

  companion object {
    fun parse(version: String): Version {
      val parts = try {
        version.split(".").map { it.toInt() }
      } catch (e: Exception) {
        throw IllegalArgumentException("Invalid version format '$version': $e")
      }

      return Version(
        major = parts.getOrElse(0) { 0 },
        minor = parts.getOrElse(1) { 0 },
        patch = parts.getOrElse(2) { 0 }
      )
    }
  }
}

@NoArg
data class Population(
  val name: String,
  val cardinality: Int,
  val version: VersionRange,
)

@NoArg
data class DataAvailabilityPolicy(
  val datasetUri: String,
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
