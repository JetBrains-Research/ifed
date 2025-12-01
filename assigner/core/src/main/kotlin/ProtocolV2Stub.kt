package org.jetbrains.ifed.assigner.core

import io.temporal.client.WorkflowClient
import org.jetbrains.ifed.assigner.api.http.*
import org.jetbrains.ifed.driver.api.temporal.AgentSubmission
import org.jetbrains.ifed.driver.api.temporal.FederatedIterationWorkflow
import org.slf4j.Logger
import org.slf4j.LoggerFactory.getLogger
import java.time.Duration
import java.util.*

data class ProtocolV2Context(
  val storageMirror: String?,
  val storageMirrorAgent: String?,
  val jobDelay: Duration,
)

class ProtocolV2Stub(
  private val ctx: ProtocolV2Context,
  private val client: WorkflowClient
) : ProtocolV2 {
  companion object {
    val log: Logger = getLogger(ProtocolV2Stub::class.java)
  }

  private val search = Search(client)
  override suspend fun assign(request: JobRequest): Job {
    val populations = Search.expandPopulation(request.population)
    if (populations.isEmpty()) {
      log.debug("Rejection: no population set")
      return Job(
        tasks = emptyList(), delay = ctx.jobDelay,
        jobId = ""
      )
    }

    val query = Search.makeQuery(populations)
    val jobId = UUID.randomUUID().toString()
    val tasks = search.searchActiveIterations(query, request.version, request.population, jobId).map {
      JobTask(
        taskId = it.taskId,
        iterationId = it.iterationId,
        iterationNumber = it.iterationNumber,
        population = it.population,
        engine = it.engine,
        policy = it.policy,
        plan = it.plan,
        sourceCheckpoint = it.sourceCheckpoint,
        storage = it.storage,
      )
    }

    if (tasks.isEmpty()) {
      log.debug("Rejection: no tasks found for {}", request.population)
      return Job(jobId = "", tasks = emptyList(), delay = ctx.jobDelay)
    }

    log.debug("Give ${tasks.size} tasks for agent $jobId in population ${request.population}")
    return Job(jobId = jobId, tasks = tasks, delay = Duration.ZERO)
  }

  override suspend fun propose(proposal: JobResultProposal): JobResultDecision {
    // todo: make filter in task
    if (proposal.sizeMb !in 1..<100) {
      log.debug("Rejection: invalid size ${proposal.sizeMb}")
      return JobResultDecision(jobId = proposal.jobId, upload = null)
    }

    val iteration = client.newWorkflowStub(FederatedIterationWorkflow::class.java, proposal.iterationId)
    iteration.proposeAgent(proposal)
    val upload = iteration.agentJobUpload(proposal.jobId)
    return JobResultDecision(jobId = proposal.jobId, upload = upload)
  }

  override suspend fun submit(result: JobResult): Boolean {
    log.debug("Submit result for iteration ${result.iterationId} by agent ${result.agentId}")
    val iteration = client.newWorkflowStub(FederatedIterationWorkflow::class.java, result.iterationId)
    try {
      iteration.submitAgent(AgentSubmission(agentId = result.agentId, checksum = result.checksum))
      return true
    } catch (e: Exception) {
      log.debug("Failed to submit results for iteration ${result.iterationId} by agent ${result.agentId}", e)
      return false
    }
  }
}
