package org.jetbrains.ifed.assigner.api.http

import org.jetbrains.ifed.engine.api.common.ExecutionWarning

import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.common.std.NoArg
import org.jetbrains.ifed.common.types.Capabilities
import org.jetbrains.ifed.common.types.ComputationPolicy
import org.jetbrains.ifed.engine.api.common.ComputationEngine
import org.jetbrains.ifed.population.Population
import org.jetbrains.ifed.population.Version

data class AgentTaskRequest(
  val population: String,
  val version: Version,
  val runtimeVersion: Version,
  val capabilities: Capabilities,
  val capacity: Int = Int.MAX_VALUE,
  val datasets: List<DatasetDescriptor> = emptyList(),
)

@NoArg
data class DatasetDescriptor(
  val name: String,                // DatasetIdentity.name
  val version: String,             // opaque DatasetIdentity.version — never recomputed
  val fields: Map<String, String>, // field -> short canonical type ("int32", "float32[3,32,32]")
  // the agent holds this dataset but could not describe it within the limits; `fields` is then empty
  val truncated: Boolean = false,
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
  val warnings: List<ExecutionWarning>?,
) {
  constructor(agentId: String, iterationId: String, checksum: String) : this(agentId, iterationId, checksum, null)
}

@NoArg
data class DependencyResolveRequest(
  val os: String,
  val arch: String,
  val gpu: Boolean,
  val libc: String?,
  val requestedVersions: Map<String, String>,
)

@NoArg
data class DependencyResolveResponse(
  val storage: ArtifactStorageSpec,
  val artifacts: Map<String, ArtifactReference>,
)

@NoArg
data class AgentLogEntry(
  val level: String,
  val message: String,
  val loggerName: String?,
  val timestamp: Long?,
)

@NoArg
data class AgentLogBatch(
  val agentId: String,
  val taskId: String,
  val population: String,
  val iterationId: String?,
  val entries: List<AgentLogEntry>,
)

interface AssignerAgentApi {
  suspend fun assign(request: AgentTaskRequest): AgentAssignment
  suspend fun propose(proposal: AgentProposal): AgentProposalDecision
  suspend fun submit(result: AgentSubmission): Boolean
  suspend fun resolveDependencies(request: DependencyResolveRequest): DependencyResolveResponse
  suspend fun ingestLogs(batch: AgentLogBatch)
  suspend fun abort(batch: AgentAbortBatch)
}

// Server-side union: the assigner serves both the agent protocol and operator fleet queries.
interface AssignerApi : AssignerAgentApi, AssignerFleetApi
