package org.jetbrains.ifed.assigner.core

import io.temporal.api.enums.v1.WorkflowExecutionStatus
import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowStub
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import net.logstash.logback.marker.Markers
import org.jetbrains.ifed.artifactStorage.api.ArtifactPaths
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.artifactStorage.gcp.client.GcsStorageProvider
import org.jetbrains.ifed.assigner.api.http.*
import org.jetbrains.ifed.driver.api.temporal.FederatedIterationWorkflow
import org.jetbrains.ifed.driver.api.temporal.SearchAttrs
import org.slf4j.Logger
import org.slf4j.LoggerFactory.getLogger
import java.time.Duration
import kotlin.time.toKotlinDuration

data class AssignerCoreContext(
  val longPollTimeout: Duration,
  val pollerInterval: Duration,
  val contributionSizeLimitMb: Long,
  val accessTtl: Duration,
  val searchTimeout: Duration = Duration.ofSeconds(20),
  val maxWaitingAgents: Int = 10000,
)

class AssignerCore(
  private val ctx: AssignerCoreContext,
  private val client: WorkflowClient,
  private val dependencies: DependencyRegistry,
  private val fleetPeers: FleetPeers = FleetPeers.NONE,
  private val fleetPeerClient: FleetPeerClient = FleetPeerClient.UNAVAILABLE,
) : AssignerApi, AutoCloseable {
  companion object {
    private val log: Logger = getLogger(AssignerCore::class.java)
    private val agentLog: Logger = getLogger("agent.logs")
  }

  private val search = IterationSearch(client, ctx.searchTimeout)
  private val registry = AgentRegistry(ctx.maxWaitingAgents)
  private val poller = AssignmentPoller(
    registry = registry,
    search = search,
    pollerInterval = ctx.pollerInterval,
    accessTtl = ctx.accessTtl,
  )
  private val fleetBrowser = FleetBrowser(registry, fleetPeers, fleetPeerClient)

  init {
    GcsStorageProvider.register()
  }

  fun start() {
    poller.start()
  }

  override fun close() {
    poller.close()
  }

  override suspend fun assign(request: AgentTaskRequest): AgentAssignment {
    val waiting = registry.register(request)
    try {
      return withTimeoutOrNull(ctx.longPollTimeout.toKotlinDuration()) {
        waiting.deferred.await()
      } ?: AgentAssignment(agentId = "", tasks = emptyList())
    } finally {
      registry.unregister(waiting.id)
    }
  }

  override suspend fun propose(proposal: AgentProposal): AgentProposalDecision {
    // The driver turns this id into the upload path it then signs, so reject it before signalling.
    if (!ArtifactPaths.isSafeSegment(proposal.agentId)) {
      log.debug("Rejection: agent id is not a safe path segment")
      return AgentProposalDecision(proposal, null)
    }
    if (proposal.sizeMb !in 0..ctx.contributionSizeLimitMb) {
      log.debug("Rejection: proposal size exceeds the limit (${ctx.contributionSizeLimitMb} MB): ${proposal.sizeMb} MB")
      return AgentProposalDecision(proposal, null)
    }

    val iteration = client.newWorkflowStub(FederatedIterationWorkflow::class.java, proposal.iterationId)
    val description = try {
      WorkflowStub.fromTyped(iteration).describe()
    } catch (e: Exception) {
      log.debug("Rejection: cannot describe iteration ${proposal.iterationId}", e)
      return AgentProposalDecision(proposal, null)
    }

    val status = description.status
    if (status != WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_RUNNING) {
      log.debug("Rejection: iteration ${proposal.iterationId} is not running anymore: $status")
      return AgentProposalDecision(proposal, null)
    }

    // Unset until the iteration finishes preparing, so require an explicit true rather than not-false.
    val assignable = description.typedSearchAttributes.get(SearchAttrs.ASSIGNABLE)
    if (assignable != true) {
      log.debug("Rejection: iteration ${proposal.iterationId} is not accepting proposals: assignable=$assignable")
      return AgentProposalDecision(proposal, null)
    }

    val rawApproval = try {
      iteration.propose(proposal)
      iteration.getApproval(proposal.agentId)
    } catch (e: Exception) {
      log.debug("Rejection: iteration ${proposal.iterationId} did not accept the proposal by agent ${proposal.agentId}", e)
      return AgentProposalDecision(proposal, null)
    }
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
    if (!ArtifactPaths.isSafeSegment(result.agentId)) {
      log.debug("Rejection: agent id is not a safe path segment")
      return false
    }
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
    val state = DependencyState(request.os, request.arch, request.gpu, request.libc, request.requestedVersions)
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
    log.debug("Resolved {} dependencies for os={} arch={}", response.artifacts.size, request.os, request.arch)
    return response
  }

  override suspend fun abort(batch: AgentAbortBatch) {
    // agentId/iterationId are client-supplied and unverified, so error stats are advisory, not audit-grade.
    if (batch.entries.isEmpty()) return
    for (entry in batch.entries) {
      try {
        val iteration = client.newWorkflowStub(FederatedIterationWorkflow::class.java, entry.iterationId)
        iteration.abort(entry)
      } catch (e: Exception) {
        // iteration workflow may have already completed; drop silently so the agent is shielded
        log.debug("Failed to forward abort to iteration {}: {}", entry.iterationId, e.message)
      }
    }
  }

  override suspend fun ingestLogs(batch: AgentLogBatch) {
    for (entry in batch.entries) {
      val fields = mapOf(
        "agentId" to batch.agentId,
        "taskId" to batch.taskId,
        "population" to batch.population,
        "iterationId" to (batch.iterationId ?: ""),
        "agentLogger" to (entry.loggerName ?: ""),
        "agentTimestamp" to (entry.timestamp ?: 0L),
      )
      val marker = Markers.appendEntries(fields)
      when (entry.level.uppercase()) {
        "ERROR" -> agentLog.error(marker, "{}", entry.message)
        "WARN" -> agentLog.warn(marker, "{}", entry.message)
        "DEBUG" -> agentLog.debug(marker, "{}", entry.message)
        "TRACE" -> agentLog.trace(marker, "{}", entry.message)
        else -> agentLog.info(marker, "{}", entry.message)
      }
    }
  }

  override suspend fun browse(filter: FleetFilter, local: Boolean): FleetSnapshot =
    if (local) fleetBrowser.local(filter) else fleetBrowser.browse(filter)

}
