package org.jetbrains.ifed.driver.core

import io.temporal.activity.ActivityOptions
import io.temporal.common.SearchAttributeUpdate
import io.temporal.workflow.Workflow
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.assigner.api.http.AgentProposal
import org.jetbrains.ifed.assigner.api.http.AgentProposalUpload
import org.jetbrains.ifed.assigner.api.http.AgentSubmission
import org.jetbrains.ifed.assigner.api.http.AgentTask
import org.jetbrains.ifed.driver.api.http.FederatedIteration
import org.jetbrains.ifed.driver.api.http.FederatedIterationResult
import org.jetbrains.ifed.driver.api.temporal.FederatedIterationWorkflow
import org.jetbrains.ifed.driver.api.temporal.SearchAttrs
import org.jetbrains.ifed.executor.api.*
import org.jetbrains.ifed.executor.api.Constants.Companion.EXECUTION_TASK_QUEUE
import java.time.Duration

class FederatedIterationWorkflowImpl : FederatedIterationWorkflow {
  companion object {
    private val log = Workflow.getLogger(FederatedIterationWorkflowImpl::class.java)
    const val AVG_UPLOAD_SPEED_MPS = 3
    const val BASE_TIMEOUT_SECS: Long = 10
  }

  private val proposalQueue = Workflow.newWorkflowQueue<AgentProposal>(Int.MAX_VALUE)
  private val submissionQueue = Workflow.newWorkflowQueue<AgentSubmission>(Int.MAX_VALUE)

  private lateinit var iteration: FederatedIteration
  private lateinit var agentPlan: ArtifactReference
  private lateinit var prepared: PreparationResult
  private lateinit var iterationId: String

  override fun execute(iteration: FederatedIteration): FederatedIterationResult {
    log.debug("Executing federated iteration workflow: {}", iteration)
    this.iteration = iteration
    iterationId = Workflow.getInfo().workflowId
    agentPlan = extractAgentPlan()
    prepared = prepare()
    val submissions = mutableMapOf<String, AgentSubmission>()
    while (submissions.size < iteration.population.cardinality) {
      val proposalLimit = iteration.population.cardinality - submissions.size
      val proposals = collectProposals(proposalLimit)
      submissions += collectSubmissions(proposals)
      log.info("Iteration submissions collected: current=${submissions.size}, target=${iteration.population.cardinality}, iteration=$iterationId")
    }

    val aggregated = aggregate(submissions)
    log.debug("Aggregation finished, result: ${iteration.computation.targetCheckpoint}")
    return FederatedIterationResult(
      targetCheckpoint = finalize(aggregated.checkpoint, prepared.interCheckpoint)
    )
  }

  private fun setReadyForProposals(allow: Boolean) {
    if (allow) {
      setPopulationIndex(iteration.population.name)
      setAssignableIndex(true)
    } else {
      setAssignableIndex(false)
    }
  }

  private fun extractAgentPlan(): ArtifactReference {
    if (!iteration.computation.agentPlan.checksum.isEmpty()) return iteration.computation.agentPlan

    // @note: need to patch clientPlan because Google made it dependent on iterationNumber
    log.info("Iteration agent plan extraction: iteration=$iterationId")
    val executor = getExecutor(iteration.computation.heartbeatTimeout)
    val result = executor.extractAgentPlan(
      AgentPlanArgs(
        taskId = iteration.taskId,
        iterationNumber = iteration.iterationNumber,
        plan = iteration.computation.serverPlan,
        storage = iteration.storage,
        engine = iteration.computation.engine,
        clientPlan = "${iteration.computation.workDir}/agent_plan.pb",
      )
    )

    log.debug("Agent plan extraction phase completed: {}", result)
    return result.plan
  }

  override fun propose(proposal: AgentProposal) {
    proposalQueue.put(proposal)
  }

  override fun submit(submission: AgentSubmission) {
    submissionQueue.put(submission)
  }

  override fun agentTask(agentId: String) = AgentTask(
    agentIdDeprecated = agentId,
    taskId = iteration.taskId,
    population = iteration.population,
    iterationId = iterationId,
    iterationNumber = iteration.iterationNumber,
    engine = iteration.computation.engine,
    plan = agentPlan,
    sourceCheckpoint = prepared.agentCheckpoint,
    targetCheckpointDeprecated = makeTargetPath(agentId),
    storage = iteration.storage,
    policy = iteration.computation.policy,
    datasets = iteration.computation.argDatasets,
  )

  override fun getApproval(agentId: String) = AgentProposalUpload(
    checkpoint = makeTargetPath(agentId),
    storage = iteration.storage
  )

  private fun makeTargetPath(agentId: String) = "${iteration.computation.workDir}/$agentId/checkpoint".removePrefix("/")

  private fun prepare(): PreparationResult {
    log.info("Iteration prepare phase: iteration=$iterationId")
    val executor = getExecutor(iteration.computation.heartbeatTimeout)
    return executor.prepare(
      PreparationArgs(
        taskId = iteration.taskId,
        storage = iteration.storage,
        engine = iteration.computation.engine,
        plan = iteration.computation.serverPlan,
        serverCheckpoint = iteration.computation.sourceCheckpoint,
        interCheckpoint = "${iteration.computation.workDir}/inter.ckpt",
        agentCheckpoint = "${iteration.computation.workDir}/agent.ckpt",
      )
    )
  }

  private fun finalize(
    aggregatedCheckpoint: ArtifactReference,
    interCheckpoint: ArtifactReference
  ): ArtifactReference {
    log.info("Iteration finalize phase: iteration=$iterationId")
    val executor = getExecutor(iteration.computation.heartbeatTimeout)
    val result = executor.finalize(
      FinalizationArgs(
        taskId = iteration.taskId,
        storage = iteration.storage,
        engine = iteration.computation.engine,
        plan = iteration.computation.serverPlan,
        aggregatedCheckpoint = aggregatedCheckpoint,
        interCheckpoint = interCheckpoint,
        serverCheckpoint = iteration.computation.targetCheckpoint,
      )
    )

    return result.checkpoint
  }

  private fun aggregate(submissions: Map<String, AgentSubmission>): AggregationResult {
    val executor = getExecutor(iteration.computation.heartbeatTimeout)
    log.info("Iteration aggregation phase: submissions=${submissions.size}, iteration=$iterationId")
    val storage = createArtifactStorage(iteration.storage)
    return executor.aggregate(
      AggregationArgs(
        taskId = iteration.taskId,
        iterationNumber = iteration.iterationNumber,
        plan = iteration.computation.serverPlan,
        sourceCheckpoints = storage.group(
          prefix = iteration.computation.workDir,
          refs = submissions.map {
            ArtifactReference(
              path = makeTargetPath(it.value.agentId),
              checksum = it.value.checksum
            )
          }
        ),
        targetCheckpoint = iteration.computation.targetCheckpoint,
        engine = iteration.computation.engine,
        storage = iteration.storage,
      )
    )
  }

  private fun collectProposals(limit: Int): Map<String, AgentProposal> {
    val proposals = mutableMapOf<String, AgentProposal>()
    setReadyForProposals(true)
    log.info("Iteration proposal collection start: limit=$limit, iteration=$iterationId")
    while (proposals.size < limit) {
      val proposal = proposalQueue.cancellableTake()
      proposals[proposal.agentId] = proposal
    }

    log.info("Iteration proposal collection finish: iteration=$iterationId")
    setReadyForProposals(false)
    return proposals
  }

  private fun collectSubmissions(proposals: Map<String, AgentProposal>): Map<String, AgentSubmission> {
    val maxSizeMb = proposals.map { it.value.sizeMb }.maxOrNull() ?: 0
    val proposeToSubmitTimeout = Duration.ofSeconds(BASE_TIMEOUT_SECS + 3 * maxSizeMb / AVG_UPLOAD_SPEED_MPS)
    log.debug("Collecting submissions for {} agents with timeout {}", proposals.size, proposeToSubmitTimeout)
    val submissions = mutableMapOf<String, AgentSubmission>()
    while (submissions.size < proposals.size) {
      val submission = submissionQueue.cancellablePoll(proposeToSubmitTimeout) ?: break
      if (submission.agentId !in proposals) {
        log.debug("Submission for agent ${submission.agentId} ignored: not found")
        continue
      }

      submissions[submission.agentId] = submission
      log.debug("Agent submission collected: {}", submission)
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
