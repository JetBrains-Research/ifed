package org.jetbrains.ifed.assigner.api.http

import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.common.std.NativePlatform
import org.jetbrains.ifed.common.std.NoArg
import org.jetbrains.ifed.common.types.ComputationPolicy
import org.jetbrains.ifed.engine.api.common.ComputationEngine
import org.jetbrains.ifed.population.Population
import org.jetbrains.ifed.population.Version
import java.time.Duration

data class AgentTaskRequest(
  val population: String,
  val version: Version,
)

@NoArg
data class AgentTask(
  val taskId: String,
  val iterationId: String,
  val iterationNumber: Long,
  val population: Population,
  val engine: ComputationEngine,
  val policy: ComputationPolicy,
  val plan: ArtifactReference,
  val state: ArtifactReference,
  val storage: ArtifactStorageSpec,
)

data class AgentAssignment(
  val agentId: String,
  val tasks: List<AgentTask>,
  val delay: Duration,
)

@NoArg
data class AgentProposal(
  val agentId: String,
  val iterationId: String,
  val sizeMb: Long,
)

@NoArg
data class AgentProposalUpload(
  val path: String,
  val storage: ArtifactStorageSpec,
)

data class AgentProposalDecision(
  val agentId: String,
  val iterationId: String,
  val upload: AgentProposalUpload?,
) {
  constructor(proposal: AgentProposal, upload: AgentProposalUpload?) : this(
    agentId = proposal.agentId,
    iterationId = proposal.iterationId,
    upload = upload
  )
}

@NoArg
data class AgentSubmission(
  val agentId: String,
  val iterationId: String,
  val checksum: String,
)

@NoArg
data class DependencyResolveRequest(
  val platform: NativePlatform,
  val capabilities: List<String>,
  val requestedVersions: Map<String, String>,
)

@NoArg
data class DependencyResolveResponse(
  val storage: ArtifactStorageSpec,
  val artifacts: Map<String, ArtifactReference>,
)

interface AssignerApi {
  suspend fun assign(request: AgentTaskRequest): AgentAssignment
  suspend fun propose(proposal: AgentProposal): AgentProposalDecision
  suspend fun submit(result: AgentSubmission): Boolean
  suspend fun resolveDependencies(request: DependencyResolveRequest): DependencyResolveResponse
}
