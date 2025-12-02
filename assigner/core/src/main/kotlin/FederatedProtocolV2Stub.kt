package org.jetbrains.ifed.assigner.core

import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowStub
import org.jetbrains.ifed.assigner.api.http.*
import org.jetbrains.ifed.driver.api.temporal.FederatedIterationWorkflow
import org.jetbrains.ifed.driver.api.temporal.SearchAttrs
import org.slf4j.Logger
import org.slf4j.LoggerFactory.getLogger
import java.time.Duration
import java.util.*

data class FederatedProtocolV2Context(
  val agentPollInterval: Duration,
  val contributionSizeLimitMb: Long,
)

class FederatedProtocolV2Stub(
  private val ctx: FederatedProtocolV2Context,
  private val client: WorkflowClient
) : FederatedProtocolV2 {
  companion object {
    val log: Logger = getLogger(FederatedProtocolV2Stub::class.java)
  }

  private val search = IterationSearch(client)
  override suspend fun assign(request: AgentRequest): AgentSession {
    val populations = IterationSearch.expandPopulation(request.population)
    if (populations.isEmpty()) {
      log.debug("Rejection: no population set")
      return AgentSession(
        tasks = emptyList(), delay = ctx.agentPollInterval,
        agentId = ""
      )
    }

    val query = IterationSearch.makeQuery(populations)
    val jobId = UUID.randomUUID().toString()
    val tasks = search.searchAgentTasks(query, request.version, request.population, jobId)
    if (tasks.isEmpty()) {
      log.debug("Rejection: no tasks found for {}", request.population)
      return AgentSession(agentId = "", tasks = emptyList(), delay = ctx.agentPollInterval)
    }

    log.debug("Give ${tasks.size} tasks for agent $jobId in population ${request.population}")
    return AgentSession(agentId = jobId, tasks = tasks, delay = Duration.ZERO)
  }

  override suspend fun propose(proposal: AgentProposal): AgentProposalDecision {
    // todo: DDoS protection: make rate limiter on http level (<100 rps)
    // todo: make size filter in task
    if (proposal.sizeMb !in 0..ctx.contributionSizeLimitMb) {
      log.debug("Rejection: proposal size exceeds the limit (${ctx.contributionSizeLimitMb} MB): ${proposal.sizeMb} MB")
      return AgentProposalDecision(agentId = proposal.agentId, upload = null)
    }

    val iteration = client.newWorkflowStub(FederatedIterationWorkflow::class.java, proposal.iterationId)
    val description = WorkflowStub.fromTyped(iteration).describe()
    val assignable = description.typedSearchAttributes.get(SearchAttrs.ASSIGNABLE)
    if (assignable == false) {
      log.debug("Rejection: iteration ${proposal.iterationId} is not assignable anymore")
      return AgentProposalDecision(agentId = proposal.agentId, upload = null)
    }

    iteration.propose(proposal)
    val approval = iteration.getApproval(proposal.agentId)
    return AgentProposalDecision(proposal.agentId, approval)
  }

  override suspend fun submit(result: AgentSubmission): Boolean {
    log.debug("Submit result for iteration ${result.iterationId} by agent ${result.agentId}")
    val iteration = client.newWorkflowStub(FederatedIterationWorkflow::class.java, result.iterationId)
    try {
      iteration.submit(
        AgentSubmission(
          agentId = result.agentId,
          iterationId = result.iterationId,
          checksum = result.checksum
        )
      )
      return true
    } catch (e: Exception) {
      log.debug("Failed to submit results for iteration ${result.iterationId} by agent ${result.agentId}", e)
      return false
    }
  }
}
