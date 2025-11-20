package org.jetbrains.ifed.driver.core

import io.temporal.activity.ActivityOptions
import io.temporal.common.SearchAttributeUpdate
import io.temporal.workflow.Workflow
import org.jetbrains.ifed.artifactStorage.api.ArtifactGroupReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.driver.api.*
import org.jetbrains.ifed.executor.api.AggregationArgs
import org.jetbrains.ifed.executor.api.AggregationResult
import org.jetbrains.ifed.executor.api.ClientPlanArgs
import org.jetbrains.ifed.executor.api.Constants.Companion.EXECUTION_TASK_QUEUE
import org.jetbrains.ifed.executor.api.ExecutionActivity
import java.time.Duration

class FederatedIterationWorkflowImpl : FederatedIterationWorkflow {
  companion object {
    private val log = Workflow.getLogger(FederatedIterationWorkflowImpl::class.java)
  }

  private val submissionQueue = Workflow.newWorkflowQueue<AgentSubmission>(Int.MAX_VALUE)
  private lateinit var context: FederatedIteration

  override fun execute(ctx: FederatedIteration): FederatedIterationResult {
    log.debug("Executing federated iteration workflow: {}", ctx)
    context = ctx.let {
      // @note: patch clientPlan because Google made it dependent on iterationNumber
      // todo: remake: set the target destination for client phase
      if (it.computation.agentPlan.checksum.isEmpty()) {
        val itDraft = it.copy(
          computation = it.computation.copy(
            agentPlan = ArtifactReference("${it.computation.workDir}/agentPlan.pb")
          )
        )

        it.copy(computation = it.computation.copy(agentPlan = getClientPhase(itDraft)))
      } else it
    }

    return executeImpl()
  }

  private fun executeImpl(): FederatedIterationResult {
    setPopulationIndex(context.population.name)
    setAssignableIndex(true)
    val submissions = mutableMapOf<String, AgentSubmission>()
    while (submissions.size < context.population.cardinality) {
      val submissionLimit = context.population.cardinality - submissions.size
      submissions += collectSubmissions(submissionLimit)
      log.debug("Submissions collected in total: ${submissions.size}")
      // todo: impl continue-as-new in order to support big populations
      // todo: make a state with signal queues, save/restore state
    }

    log.debug("All submissions collected, starting aggregation")
    setAssignableIndex(false)
    val aggregationResult = aggregate(submissions)
    log.debug("Aggregation finished, result: ${context.computation.targetCheckpoint}")
    return FederatedIterationResult(
      targetCheckpoint = aggregationResult.targetCheckpoint,
    )
  }

  override fun submitAgent(submission: AgentSubmission) {
    submissionQueue.put(submission)
  }

  override fun describe() = context

  private fun getClientPhase(iteration: FederatedIteration): ArtifactReference {
    val executor = getExecutor(iteration.computation.heartbeatTimeout)
    val result = executor.createClientPlan(
      ClientPlanArgs(
        taskId = iteration.taskId,
        iterationNumber = iteration.iterationNumber,
        plan = iteration.computation.serverPlan,
        storage = iteration.storage,
        engine = iteration.computation.engine,
        clientPlan = iteration.computation.agentPlan.path,
      )
    )
    log.debug("Client phase completed: {}", result)
    return result.clientPlan
  }

  private fun aggregate(submissions: Map<String, AgentSubmission>): AggregationResult {
    val executor = getExecutor(context.computation.heartbeatTimeout)
    val iterationId = Workflow.getInfo().workflowId
    log.debug("Starting aggregation of ${submissions.size} submissions for iteration $iterationId")
    return executor.aggregate(
      AggregationArgs(
        taskId = context.taskId,
        iterationNumber = context.iterationNumber,
        plan = context.computation.serverPlan,
        sourceCheckpoints = ArtifactGroupReference(
          dir = context.computation.workDir,
          refs = submissions.map { it.value.checkpoint }
        ),
        targetCheckpoint = context.computation.targetCheckpoint,
        engine = context.computation.engine,
        storage = context.storage,
      )
    )
  }

  private fun collectSubmissions(limit: Int): Map<String, AgentSubmission> {
    val submissions = mutableMapOf<String, AgentSubmission>()
    while (submissions.size < limit) {
      val submission = submissionQueue.take()
      submissions[submission.agentId] = submission
      log.info("Agent submission collected: {}", submission)
    }

    return submissions
  }

  private fun setAssignableIndex(value: Boolean) {
    val assignable = SearchAttributeUpdate.valueSet(SearchAttrs.ASSIGNABLE, value)
    Workflow.upsertTypedSearchAttributes(assignable)
    log.debug("Index by ${SearchAttrs.ASSIGNABLE.name} == '$value'")
  }

  private fun setPopulationIndex(value: String) {
    val population = SearchAttributeUpdate.valueSet(SearchAttrs.POPULATION, value)
    Workflow.upsertTypedSearchAttributes(population)
    log.debug("Index by ${SearchAttrs.POPULATION.name} == '$value' ")
  }

  private fun getExecutor(timeout: Duration) = Workflow.newActivityStub(
    ExecutionActivity::class.java,
    ActivityOptions.newBuilder()
      .setHeartbeatTimeout(timeout)
      .setStartToCloseTimeout(timeout.multipliedBy(100))
      .setTaskQueue(EXECUTION_TASK_QUEUE)
      .build()
  )
}
