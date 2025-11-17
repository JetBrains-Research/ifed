package org.jetbrains.ifed.driver.core

import io.temporal.activity.ActivityOptions
import io.temporal.common.SearchAttributeUpdate
import io.temporal.workflow.Workflow
import org.jetbrains.ifed.aggregator.api.AggregationArgs
import org.jetbrains.ifed.aggregator.api.AggregationResult
import org.jetbrains.ifed.aggregator.api.ClientPlanArgs
import org.jetbrains.ifed.aggregator.api.Constants.Companion.EXECUTION_TASK_QUEUE
import org.jetbrains.ifed.aggregator.api.ExecutionActivity
import org.jetbrains.ifed.artifactStorage.api.ArtifactGroupReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.common.temporal.nonRetryable
import org.jetbrains.ifed.driver.api.*
import java.time.Duration

class FederatedIterationWorkflowImpl : FederatedIterationWorkflow {
  companion object {
    private val log = Workflow.getLogger(FederatedIterationWorkflowImpl::class.java)
  }

  private val submissionQueue = Workflow.newWorkflowQueue<AgentSubmission>(Int.MAX_VALUE)
  private lateinit var iteration: FederatedIteration

  override fun execute(spec: FederatedIteration): FederatedIterationResult {
    log.debug("Executing federated iteration workflow: {}", spec)
    this.iteration = validate(spec).copy(
      // @note: patch clientPlan because google made it dependent on iterationNumber
      computation = spec.computation.copy(
        clientPlan = getClientPhase(spec) // todo: remake: set the target destination for client phase
      )
    )

    setupSearchAttributes(spec)
    val submissions = mutableMapOf<String, AgentSubmission>()
    while (submissions.size < spec.population.cardinality.min) {
      val submissionLimit = spec.population.cardinality.min - submissions.size
      submissions += collectSubmissions(submissionLimit)
      log.debug("Submissions collected in total: ${submissions.size}")
      // todo: impl continue-as-new in order to support big populations
      // todo: make a state with signal queues, save/restore state
    }

    log.debug("All submissions collected, starting aggregation")
    setAssignable(false)
    val aggregationResult = aggregate(submissions)
    log.debug("Aggregation finished, result: ${spec.computation.targetCheckpoint}")
    return FederatedIterationResult(
      targetCheckpoint = aggregationResult.targetCheckpoint,
    )
  }

  override fun submitAgent(submission: AgentSubmission) {
    submissionQueue.put(submission)
  }

  override fun describe() = iteration

  private fun getClientPhase(iteration: FederatedIteration): ArtifactReference {
    val executor = getExecutor(iteration.computation.clientPhaseBuildingTimeout)
    val result = executor.createClientPlan(
      ClientPlanArgs(
        taskId = iteration.taskId,
        iterationNumber = iteration.iterationNumber,
        plan = iteration.computation.plan,
        storage = iteration.storage,
        engine = iteration.computation.engine,
        clientPlan = iteration.computation.clientPlan.path,
      )
    )
    log.debug("Client phase completed: {}", result)
    return result.clientPlan
  }

  private fun aggregate(submissions: Map<String, AgentSubmission>): AggregationResult {
    val executor = getExecutor(iteration.computation.aggregateTimeout)
    val iterationId = Workflow.getInfo().workflowId
    log.debug("Starting aggregation of ${submissions.size} submissions for iteration $iterationId")
    return executor.aggregate(
      AggregationArgs(
        taskId = iteration.taskId,
        iterationNumber = iteration.iterationNumber,
        plan = iteration.computation.plan,
        sourceCheckpoints = ArtifactGroupReference(
          dir = iteration.computation.workDir,
          refs = submissions.map { it.value.checkpoint }
        ),
        targetCheckpoint = iteration.computation.targetCheckpoint,
        engine = iteration.computation.engine,
        storage = iteration.storage,
      )
    )
  }

  private fun validate(iteration: FederatedIteration) = iteration.population.cardinality.let {
    try {
      require(it.min > 0) { "Population cardinality must be greater than 0" }
      require(it.max >= it.min) { "Population cardinality range must be valid" }
    } catch (e: Exception) {
      throw nonRetryable(e)
    }

    iteration
  }

  private fun collectSubmissions(limit: Int): Map<String, AgentSubmission> {
    val submissions = mutableMapOf<String, AgentSubmission>()
    while (submissions.size < limit) {
      val submission = submissionQueue.take()
      submissions[submission.agentId] = submission
    }

    return submissions
  }

  private fun setAssignable(value: Boolean) {
    val assignable = SearchAttributeUpdate.valueSet(SearchAttrs.ASSIGNABLE, value)
    Workflow.upsertTypedSearchAttributes(assignable)
    log.debug("Set ${SearchAttrs.ASSIGNABLE.name} to '$value'")
  }

  private fun setupSearchAttributes(iteration: FederatedIteration) {
    val population = SearchAttributeUpdate.valueSet(SearchAttrs.POPULATION, iteration.population.name)
    Workflow.upsertTypedSearchAttributes(population)
    setAssignable(true)
    log.debug("Search attributes have been set up")
  }

  private fun getExecutor(timeout: Duration) = Workflow.newActivityStub(
    ExecutionActivity::class.java,
    ActivityOptions.newBuilder()
      .setStartToCloseTimeout(timeout)
      .setTaskQueue(EXECUTION_TASK_QUEUE)
      .build()
  )
}
