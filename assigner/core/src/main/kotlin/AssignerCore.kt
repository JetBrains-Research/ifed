package org.jetbrains.ifed.assigner.core

import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowStub
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.artifactStorage.gcp.client.GcsStorageProvider
import org.jetbrains.ifed.assigner.api.http.*
import org.jetbrains.ifed.driver.api.temporal.FederatedIterationWorkflow
import org.jetbrains.ifed.driver.api.temporal.SearchAttrs
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.slf4j.Logger
import org.slf4j.LoggerFactory.getLogger
import java.time.Duration
import java.util.*

data class AssignerCoreContext(
  val agentPollInterval: Duration,
  val contributionSizeLimitMb: Long,
  val accessTtl: Duration,
  val searchTimeout: Duration = Duration.ofSeconds(20),
)

class AssignerCore(
  private val ctx: AssignerCoreContext,
  private val client: WorkflowClient,
  private val dependencies: DependencyRegistry,
) : AssignerApi {
  companion object {
    private val log: Logger = getLogger(AssignerCore::class.java)
  }

  private val search = IterationSearch(client, ctx.searchTimeout)

  init {
    GcsStorageProvider.register()
  }

  override suspend fun assign(request: AgentTaskRequest): AgentAssignment {
    val populations = IterationSearch.expandPopulation(request.population)
    val query = IterationSearch.makeQuery(populations)
    val jobId = UUID.randomUUID().toString()
    // TFF is not supported because there is no agent-side engine
    val engines = setOf(ExecutionEngineType.KOTLIN, ExecutionEngineType.PYTORCH)
    val tasks = search.searchAgentTasks(query, request.version, request.population, engines, ctx.accessTtl)
    if (tasks.isEmpty()) {
      log.debug("Rejection: no tasks found for {}", request.population)
      return AgentAssignment(agentId = "", tasks = emptyList(), delay = ctx.agentPollInterval)
    }

    log.debug("Give ${tasks.size} tasks for agent $jobId in population ${request.population}")
    return AgentAssignment(agentId = jobId, tasks = tasks, delay = ctx.agentPollInterval)
  }

  override suspend fun propose(proposal: AgentProposal): AgentProposalDecision {
    if (proposal.sizeMb !in 0..ctx.contributionSizeLimitMb) {
      log.debug("Rejection: proposal size exceeds the limit (${ctx.contributionSizeLimitMb} MB): ${proposal.sizeMb} MB")
      return AgentProposalDecision(proposal, null)
    }

    val iteration = client.newWorkflowStub(FederatedIterationWorkflow::class.java, proposal.iterationId)
    val description = WorkflowStub.fromTyped(iteration).describe()
    val assignable = description.typedSearchAttributes.get(SearchAttrs.ASSIGNABLE)
    if (assignable == false) {
      log.debug("Rejection: iteration ${proposal.iterationId} is not assignable anymore")
      return AgentProposalDecision(proposal, null)
    }

    iteration.propose(proposal)
    val rawApproval = iteration.getApproval(proposal.agentId)
    val approval = withContext(Dispatchers.IO) {
      createArtifactStorage(rawApproval.storage).use { storage ->
        AgentProposalUpload(
          path = storage.writeAccess(rawApproval.path, ctx.accessTtl),
          storage = storage.accessStorage,
        )
      }
    }
    return AgentProposalDecision(proposal, approval)
  }

  override suspend fun submit(result: AgentSubmission): Boolean {
    log.debug("Submit result for iteration ${result.iterationId} by agent ${result.agentId}")
    val iteration = client.newWorkflowStub(FederatedIterationWorkflow::class.java, result.iterationId)
    try {
      iteration.submit(result)
      return true
    } catch (e: Exception) {
      log.debug("Failed to submit results for iteration ${result.iterationId} by agent ${result.agentId}", e)
      return false
    }
  }

  override suspend fun resolveDependencies(request: DependencyResolveRequest): DependencyResolveResponse {
    val state = DependencyState(request.platform, request.capabilities, request.requestedVersions)
    val resolution = dependencies.resolve(state)
    if (resolution.toInstall.isEmpty()) {
      return DependencyResolveResponse(storage = resolution.storage, artifacts = emptyMap())
    }

    val response = withContext(Dispatchers.IO) {
      createArtifactStorage(resolution.storage).use { storage ->
        val artifacts = resolution.toInstall.mapValues { (name, ref) ->
          try {
            storage.readAccess(ref, ctx.accessTtl)
          } catch (e: Exception) {
            log.debug("Failed to generate read access for dependency '{}': {}", name, e.message)
            ref
          }
        }
        DependencyResolveResponse(storage = storage.accessStorage, artifacts = artifacts)
      }
    }
    log.debug("Resolved {} dependencies for platform={}", response.artifacts.size, request.platform)
    return response
  }

}
