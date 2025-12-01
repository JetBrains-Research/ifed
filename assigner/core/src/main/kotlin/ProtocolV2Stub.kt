package org.jetbrains.ifed.assigner.core

import io.temporal.client.WorkflowClient
import org.jetbrains.ifed.assigner.api.http.Job
import org.jetbrains.ifed.assigner.api.http.JobRequest
import org.jetbrains.ifed.assigner.api.http.JobTaskResult
import org.jetbrains.ifed.assigner.api.http.ProtocolV2
import org.jetbrains.ifed.driver.api.temporal.AgentSubmission
import org.jetbrains.ifed.driver.api.temporal.FederatedIterationWorkflow
import org.slf4j.LoggerFactory.getLogger
import java.time.Duration
import java.util.*

data class ProtocolV2Context(
  val storageMirror: String? = null,
  val storageMirrorAgent: String? = null,
  val jobDelay: Duration = Duration.ofSeconds(0),
)

class ProtocolV2Stub(
  private val ctx: ProtocolV2Context,
  private val client: WorkflowClient
) : ProtocolV2 {
  companion object {
    val log = getLogger(ProtocolV2Stub::class.java)
  }

  private val search = Search(client)
  override suspend fun getJob(request: JobRequest): Job {
    val populations = Search.expandPopulation(request.population)
    if (populations.isEmpty()) {
      log.debug("Rejection: no population set")
      return Job(tasks = emptyList(), delay = ctx.jobDelay)
    }

    val query = Search.makeQuery(populations)
    val agentId = UUID.randomUUID().toString()
    val tasks = search.searchActiveIterations(query, request.version, request.population, agentId)
    if (tasks.isEmpty()) {
      log.debug("Rejection: no tasks found for {}", request.population)
      return Job(tasks = emptyList(), delay = ctx.jobDelay)
    }

    log.debug("Give ${tasks.size} tasks for agent $agentId in population ${request.population}")
    return Job(tasks = tasks, delay = Duration.ZERO)
  }

  override suspend fun submit(result: JobTaskResult) {
    log.debug("Submit result for iteration ${result.iterationId} by agent ${result.agentId}")
    val iteration = client.newWorkflowStub(FederatedIterationWorkflow::class.java, result.iterationId)
    iteration.submitAgent(AgentSubmission(agentId = result.agentId, checksum = result.checksum))
  }
}
