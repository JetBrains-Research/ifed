package org.jetbrains.ifed.driver.api

import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.engine.api.ComputationEngine
import java.time.Duration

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

  constructor() : this(Version(), Version())
}

data class Version(
  val major: Int,
  val minor: Int,
  val patch: Int,
) : Comparable<Version> {
  constructor() : this(0, 0, 0)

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
  val name: String,
  val cardinality: Int,
  val version: VersionRange,
) {
  constructor() : this("", 0, VersionRange())
}

data class DataAvailabilityPolicy(
  val datasetUri: String,
  val minCount: Int,
) {
  constructor() : this("", 0)
}

data class AssignSeparationPolicy(
  val iterationDelta: Long,
) {
  @Suppress("UNUSED_PARAMETER") // for Temporal serialization
  constructor() : this(0)
}

data class ComputationPolicy(
  val dataAvailability: DataAvailabilityPolicy?,
  val assignSeparation: AssignSeparationPolicy?,
) {
  constructor() : this(null, null)
}

data class Computation(
  val engine: ComputationEngine,
  val workDir: String,
  val serverPlan: ArtifactReference,
  val agentPlan: ArtifactReference,
  val sourceCheckpoint: ArtifactReference,
  val targetCheckpoint: String,
  val heartbeatTimeout: Duration,
  val policy: ComputationPolicy,
) {
  constructor() : this(
    ComputationEngine(), "", ArtifactReference(), ArtifactReference(), ArtifactReference(),
    "", Duration.ZERO, ComputationPolicy()
  )
}

data class FederatedTask(
  val population: Population,
  val computation: Computation,
  val storage: ArtifactStorageSpec,
  val iterationCount: Long,
) {
  constructor() : this(Population(), Computation(), ArtifactStorageSpec.Unknown, 0)
}

data class FederatedTaskStatus(
  val taskId: String,
  val result: FederatedTaskResult?,
  val error: String?,
) {
  @Suppress("UNUSED_PARAMETER") // for Temporal serialization
  constructor() : this("", null, null)
}

fun FederatedTaskStatus.isFinished() = this.result != null || this.error != null

data class FederatedTaskResult(
  val targetCheckpoint: ArtifactReference,
  val storage: ArtifactStorageSpec,
) {
  @Suppress("UNUSED_PARAMETER") // for Temporal serialization
  constructor() : this(ArtifactReference(), ArtifactStorageSpec.Unknown)
}

data class FederatedIteration(
  val taskId: String,
  val iterationNumber: Long,
  val population: Population,
  val computation: Computation,
  val storage: ArtifactStorageSpec,
) {
  constructor() : this("", 0, Population(), Computation(), ArtifactStorageSpec.Unknown)
}

data class AgentTask(
  val agentId: String,
  val taskId: String,
  val iterationId: String,
  val iterationNumber: Long,
  val population: Population,
  val engine: ComputationEngine,
  val policy: ComputationPolicy,
  val plan: ArtifactReference,
  val sourceCheckpoint: ArtifactReference,
  val targetCheckpoint: String,
  val storage: ArtifactStorageSpec,
) {
  constructor() : this(
    "", "", "", 0, Population(), ComputationEngine(), ComputationPolicy(),
    ArtifactReference(), ArtifactReference(), "", ArtifactStorageSpec.Unknown
  )
}

data class FederatedIterationResult(
  val targetCheckpoint: ArtifactReference,
) {
  @Suppress("UNUSED_PARAMETER") // for Temporal serialization
  constructor() : this(ArtifactReference())
}

data class AgentSubmission(
  val agentId: String,
  val checkpoint: ArtifactReference,
) {
  @Suppress("UNUSED_PARAMETER") // for Temporal serialization
  constructor() : this("", ArtifactReference())
}
