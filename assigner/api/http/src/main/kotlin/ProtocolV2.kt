package org.jetbrains.ifed.assigner.api.http

import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.driver.api.http.ComputationPolicy
import org.jetbrains.ifed.driver.api.http.Population
import org.jetbrains.ifed.driver.api.http.Version
import org.jetbrains.ifed.engine.api.ComputationEngine
import java.time.Duration

data class JobRequest(
  val population: String,
  val version: Version,
)

data class JobTask(
  val taskId: String,
  val iterationId: String,
  val iterationNumber: Long,
  val population: Population,
  val engine: ComputationEngine,
  val policy: ComputationPolicy,
  val plan: ArtifactReference,
  val sourceCheckpoint: ArtifactReference,
  val storage: ArtifactStorageSpec,
)

data class Job(
  val jobId: String,
  val tasks: List<JobTask>,
  val delay: Duration,
)

data class JobResultProposal(
  val jobId: String,
  val iterationId: String,
  val checksum: String,
  val sizeMb: Long,
)

data class JobResultUpload(
  val checkpoint: String,
  val storage: ArtifactStorageSpec,
) {
  @Suppress("UNUSED_PARAMETER") // for Temporal serialization
  constructor() : this("", ArtifactStorageSpec.Unknown)
}

data class JobResultDecision(
  val jobId: String,
  val upload: JobResultUpload?,
)

data class JobResult(
  val agentId: String,
  val iterationId: String,
  val checksum: String,
)

interface ProtocolV2 {
  suspend fun assign(request: JobRequest): Job
  suspend fun propose(proposal: JobResultProposal): JobResultDecision
  suspend fun submit(result: JobResult): Boolean
}
