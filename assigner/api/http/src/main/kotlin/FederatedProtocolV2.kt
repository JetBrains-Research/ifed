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

@NoArg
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
)

data class AgentSession(
  val agentId: String,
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

@NoArg
data class AgentProposalApproval(
  val checkpoint: String,
  val storage: ArtifactStorageSpec,
)

data class AgentProposalDecision(
  val agentId: String,
  val approval: AgentProposalApproval?,
)

@NoArg
data class AgentSubmission(
  val agentId: String,
  val iterationId: String,
  val checksum: String,
)

interface FederatedProtocolV2 {
  suspend fun assign(request: AgentRequest): AgentSession
  suspend fun propose(proposal: AgentProposal): AgentProposalDecision
  suspend fun submit(result: AgentSubmission): Boolean
}
