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

  constructor() : this(
    min = Version(),
    max = Version()
  )
}

data class Version(
  val major: Int,
  val minor: Int,
  val patch: Int,
) : Comparable<Version> {
  constructor() : this(
    major = 0,
    minor = 0,
    patch = 0
  )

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
  constructor() : this(
    name = "",
    cardinality = 0,
    version = VersionRange()
  )
}

data class DataAvailabilityPolicy(
  val datasetUri: String,
  val minCount: Int,
) {
  constructor() : this(
    datasetUri = "",
    minCount = 0
  )
}

data class AssignSeparationPolicy(
  val iterationDelta: Long,
) {
  @Suppress("UNUSED_PARAMETER") // for Temporal serialization
  constructor() : this(
    iterationDelta = 0
  )
}

data class ComputationPolicy(
  val dataAvailability: DataAvailabilityPolicy?,
  val assignSeparation: AssignSeparationPolicy?,
) {
  constructor() : this(
    dataAvailability = null,
    assignSeparation = null
  )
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
    engine = ComputationEngine(),
    workDir = "",
    serverPlan = ArtifactReference(),
    agentPlan = ArtifactReference(),
    sourceCheckpoint = ArtifactReference(),
    targetCheckpoint = "",
    heartbeatTimeout = Duration.ZERO,
    policy = ComputationPolicy(),
  )
}

data class FederatedTask(
  val population: Population,
  val computation: Computation,
  val storage: ArtifactStorageSpec,
  val iterationCount: Long,
) {
  constructor() : this(
    population = Population(),
    computation = Computation(),
    storage = ArtifactStorageSpec.Unknown,
    iterationCount = 0,
  )
}

data class FederatedTaskStatus(
  val taskId: String,
  val result: FederatedTaskResult?,
  val error: String?,
) {
  constructor() : this(
    taskId = "",
    result = null,
    error = null,
  )
}

fun FederatedTaskStatus.isFinished() = this.result != null || this.error != null

data class FederatedTaskResult(
  val targetCheckpoint: ArtifactReference,
) {
  @Suppress("UNUSED_PARAMETER") // for Temporal serialization
  constructor() : this(
    targetCheckpoint = ArtifactReference(),
  )
}

data class FederatedIteration(
  val taskId: String,
  val iterationNumber: Long,
  val population: Population,
  val computation: Computation,
  val storage: ArtifactStorageSpec,
) {
  constructor() : this(
    taskId = "",
    iterationNumber = 0,
    population = Population(),
    computation = Computation(),
    storage = ArtifactStorageSpec.Unknown,
  )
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
    agentId = "",
    taskId = "",
    iterationId = "",
    iterationNumber = 0,
    population = Population(),
    engine = ComputationEngine(),
    policy = ComputationPolicy(),
    plan = ArtifactReference(),
    sourceCheckpoint = ArtifactReference(),
    targetCheckpoint = "",
    storage = ArtifactStorageSpec.Unknown,
  )
}

data class FederatedIterationResult(
  val targetCheckpoint: ArtifactReference,
) {
  @Suppress("UNUSED_PARAMETER") // for Temporal serialization
  constructor() : this(
    targetCheckpoint = ArtifactReference(),
  )
}

data class AgentSubmission(
  val agentId: String,
  val checkpoint: ArtifactReference,
) {
  @Suppress("UNUSED_PARAMETER") // for Temporal serialization
  constructor() : this(
    agentId = "",
    checkpoint = ArtifactReference(),
  )
}
