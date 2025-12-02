package org.jetbrains.ifed.assigner.api.http

import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.common.std.NoArg
import org.jetbrains.ifed.driver.api.http.ComputationPolicy
import org.jetbrains.ifed.driver.api.http.Population
import org.jetbrains.ifed.driver.api.http.Version
import org.jetbrains.ifed.engine.api.ComputationEngine
import java.time.Duration

data class AgentRequest(
  val population: String,
  val version: Version,
)

data class AgentTask(
  val agentId: String,          // todo: remove after migration to ProtocolV2
  val taskId: String,
  val iterationId: String,
  val iterationNumber: Long,
  val population: Population,
  val engine: ComputationEngine,
  val policy: ComputationPolicy,
  val plan: ArtifactReference,
  val sourceCheckpoint: ArtifactReference,
  val targetCheckpoint: String, // todo: remove after migration to ProtocolV2
  val storage: ArtifactStorageSpec,
) {
  @Suppress("UNUSED_PARAMETER") // for Temporal serialization
  constructor() : this(
    "", "", "", 0, Population(), ComputationEngine(), ComputationPolicy(),
    ArtifactReference(), ArtifactReference(), "", ArtifactStorageSpec.Unknown
  )
}

data class Job(
  val jobId: String,
  val tasks: List<AgentTask>,
  val delay: Duration,
)

@NoArg
data class AgentProposal(
  val agentId: String,
  val iterationId: String,
  val checksum: String,
  val sizeMb: Long,
)

data class AgentProposalApprove(
  val checkpoint: String,
  val storage: ArtifactStorageSpec,
) {
  @Suppress("UNUSED_PARAMETER") // for Temporal serialization
  constructor() : this("", ArtifactStorageSpec.Unknown)
}

data class AgentProposalDecision(
  val agentId: String,
  val approve: AgentProposalApprove?,
)

data class AgentSubmission(
  val agentId: String,
  val iterationId: String,
  val checksum: String,
) {
  @Suppress("UNUSED_PARAMETER") // for Temporal serialization
  constructor() : this("", "", "")
}

interface ProtocolV2 {
  suspend fun assign(request: AgentRequest): Job
  suspend fun propose(proposal: AgentProposal): AgentProposalDecision
  suspend fun submit(result: AgentSubmission): Boolean
}
