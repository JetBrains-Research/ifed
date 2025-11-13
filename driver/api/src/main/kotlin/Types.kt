package org.jetbrains.ifed.driver.api

import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageType
import org.jetbrains.ifed.engine.api.ComputationEngine
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

data class VersionRange(
  val min: Version = Version(),
  val max: Version = Version(),
) {
  companion object {
    fun of(min: String, max: String? = null) = VersionRange(
      min = Version.parse(min),
      max = Version.parse(max ?: min)
    )
  }
}

data class IntRange(
  val min: Int = 0,
  val max: Int = 0,
)

data class Version(
  val major: Int = 0,
  val minor: Int = 0,
  val patch: Int = 0,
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

data class Population(
  val name: String = "",
  val cardinality: IntRange = IntRange(),
  val version: VersionRange = VersionRange(),
)

data class DataAvailabilityPolicy(
  val datasetUri: String = "",
  val minCount: Int = 0,
)

data class AssignSeparationPolicy(
  val iterationDelta: Long = 0,
)

data class ComputationPolicy(
  val dataAvailability: DataAvailabilityPolicy? = null,
  val assignSeparation: AssignSeparationPolicy? = null,
)

data class Computation(
  val engine: ComputationEngine = ComputationEngine(),
  val workDir: String = "",
  val plan: ArtifactReference = ArtifactReference(),
  val sourceCheckpoint: ArtifactReference = ArtifactReference(),
  val targetCheckpoint: String = "",
  val startToAssignTimeout: Duration = 1.minutes,
  val assignToSubmitTimeout: Duration = 1.minutes,
  val aggregateTimeout: Duration = 1.minutes,
  val policy: ComputationPolicy = ComputationPolicy(),
)

data class FederatedTask(
  val population: Population = Population(),
  val computation: Computation = Computation(),
  val storage: ArtifactStorageType = ArtifactStorageType.InPlace,
  val iterationCount: Long = 0,
)

data class FederatedTaskStatus(
  val taskId: String = "",
  val result: FederatedTaskResult? = null,
  val error: String? = null,
)

data class FederatedTaskResult(
  val targetCheckpoint: ArtifactReference = ArtifactReference(),
)

data class FederatedIteration(
  val taskId: String = "",
  val iterationNumber: Long = 0,
  val population: Population = Population(),
  val computation: Computation = Computation(),
  val storage: ArtifactStorageType = ArtifactStorageType.InPlace,
)

data class FederatedIterationResult(
  val targetCheckpoint: ArtifactReference = ArtifactReference(),
)

data class AssignedAgent(
  val agentId: String = "",
)

data class AgentSubmission(
  val agentId: String = "",
  val checkpoint: ArtifactReference = ArtifactReference(),
)
