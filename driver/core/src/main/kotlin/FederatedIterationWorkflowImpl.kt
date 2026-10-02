package org.jetbrains.ifed.driver.core

import org.jetbrains.ifed.assigner.api.http.WarningCount
import org.jetbrains.ifed.assigner.api.http.mergeWarningCounts

import io.temporal.common.SearchAttributeUpdate
import io.temporal.workflow.Async
import io.temporal.workflow.Promise
import io.temporal.workflow.Workflow
import org.jetbrains.ifed.engine.api.common.ExecutionStage
import org.jetbrains.ifed.engine.api.common.FailureReason
import org.jetbrains.ifed.assigner.api.http.FailureCount
import org.jetbrains.ifed.assigner.api.http.mergeFailureCounts
import org.jetbrains.ifed.artifactStorage.api.ArtifactGroupReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactPaths
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorage
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.assigner.api.http.AgentAbort
import org.jetbrains.ifed.assigner.api.http.AgentProposal
import org.jetbrains.ifed.assigner.api.http.AgentProposalUpload
import org.jetbrains.ifed.assigner.api.http.AgentSubmission
import org.jetbrains.ifed.assigner.api.http.AgentTask
import org.jetbrains.ifed.assigner.api.http.ErrorCategory
import org.jetbrains.ifed.assigner.api.http.ErrorPhase
import org.jetbrains.ifed.assigner.api.http.IterationErrorStats
import org.jetbrains.ifed.driver.api.http.FederatedIterationResult
import org.jetbrains.ifed.driver.api.http.IterationPhase
import org.jetbrains.ifed.driver.api.temporal.FederatedIterationWorkflow
import org.jetbrains.ifed.driver.api.temporal.FederatedTaskWorkflow
import org.jetbrains.ifed.driver.api.temporal.IterationProgress
import org.jetbrains.ifed.driver.api.temporal.SearchAttrs
import org.jetbrains.ifed.driver.api.temporal.WorkflowIteration
import org.jetbrains.ifed.executor.api.*
import org.jetbrains.ifed.meter.api.temporal.MetricsArgs
import java.nio.file.Path
import java.time.Duration

class FederatedIterationWorkflowImpl : FederatedIterationWorkflow {
  companion object {
    private val log = Workflow.getLogger(FederatedIterationWorkflowImpl::class.java)
    const val AVG_UPLOAD_SPEED_MPS = 3
    const val BASE_TIMEOUT_SECS: Long = 10
    const val ERROR_REPORTS_CAP = 1000
    const val PARENT_ERROR_SIGNAL_INTERVAL_MS: Long = 1000
    const val EAGER_NEW_AGENT_SIGNAL_LIMIT = 50
    const val PROGRESS_SIGNAL_INTERVAL_MS: Long = 1000
  }

  private val proposalQueue = Workflow.newWorkflowQueue<AgentProposal>(Int.MAX_VALUE)
  private var warningCounts = emptyList<WarningCount>()
  private val submissionQueue = Workflow.newWorkflowQueue<AgentSubmission>(Int.MAX_VALUE)

  private lateinit var iteration: WorkflowIteration
  private lateinit var agentPlan: ArtifactReference
  private lateinit var prepared: PreparationResult
  private lateinit var iterationId: String
  private lateinit var storage: ArtifactStorage

  private var metricsChain: Promise<Void?> = Workflow.newPromise(null)

  private val errorReports = mutableListOf<AgentAbort>()
  private val failedAgents = mutableSetOf<String>()
  private var parentTaskId: String? = null
  private var lastParentSignalAtMs: Long = 0
  private var pendingParentSignal: Boolean = false

  // Cumulative across proposal rounds, so the CLI counter survives a submission-round timeout.
  private val submittedAgents = mutableSetOf<String>()
  private var lastProgressSignalAtMs: Long = 0

  override fun execute(iteration: WorkflowIteration): FederatedIterationResult {
    log.debug("Executing federated iteration workflow: {}", iteration)
    this.iteration = iteration
    iterationId = Workflow.getInfo().workflowId
    parentTaskId = Workflow.getInfo().parentWorkflowId.orElse(null)
    storage = createArtifactStorage(iteration.storage)
    agentPlan = iteration.computation.agentPlan

    val expected = iteration.population.cardinality
    signalProgress(IterationPhase.PREPARE, 0, expected)
    prepared = prepare()
    if (iteration.metrics != null) prepared.metricsArtifact?.let { pushMetrics(it, "prepare") }
    val submissions = mutableMapOf<String, AgentSubmission>()
    signalProgress(IterationPhase.FEDERATE, 0, expected)
    while (submissions.size < expected) {
      val proposalLimit = expected - submissions.size
      val proposals = collectProposals(proposalLimit)
      submissions += collectSubmissions(proposals)
      warningCounts = mergeWarningCounts(submissions.values.flatMap {
        it.warnings.orEmpty().distinct().map { warning -> WarningCount(warning, 1) }
      })
      signalParentErrorStats(computeStats())
      log.info(
        "Submissions collected: current=${submissions.size}, " +
          "target=$expected, iteration=$iterationId"
      )
    }

    signalProgress(IterationPhase.AGGREGATE, submissions.size, expected)
    val aggregated = aggregate(submissions)
    log.debug("Aggregation finished, result: ${iteration.targetState}")
    if (iteration.metrics != null) aggregated.metricsArtifact?.let { pushMetrics(it, "aggregate") }

    signalProgress(IterationPhase.FINALIZE, submissions.size, expected)
    val finalized = finalize(aggregated.aggrState, prepared.interState)
    if (iteration.metrics != null) finalized.metricsArtifact?.let { pushMetrics(it, "finalize") }
    val result = FederatedIterationResult(
      targetState = finalized.serverState
    )
    if (pendingParentSignal) {
      signalParentErrorStats(computeStats())
      pendingParentSignal = false
    }
    try {
      metricsChain.get()
    } catch (e: Exception) {
      log.warn("metrics push failed (non-fatal): {}", e.message)
    }
    storage.close()
    return result
  }

  // Each server phase pushes at the same step (iteration number); slot keeps them distinct
  // for the meter's retry-dedup so all phases' metrics merge onto one iteration point.
  private fun pushMetrics(metricsArtifact: ArtifactReference, slot: String) {
    val metrics = iteration.metrics ?: return
    val args = MetricsArgs(
      bundleArtifact = metricsArtifact,
      storage = iteration.storage,
      step = iteration.iterationNumber,
      slot = slot,
      project = metrics.project,
      runName = iteration.taskId,
      backend = metrics.backend,
    )
    // Absorb each slot's failure before composing the next: a failed push must not skip the
    // remaining phases (thenCompose would propagate the exception and drop them), but the chain
    // stays sequential so a task's pushes never race init(resume=allow) into duplicate runs.
    metricsChain = metricsChain
      .thenCompose { Async.procedure { metricsStub(bestEffort = false).push(args) } }
      .exceptionally { e -> log.warn("metrics push failed (slot={}, non-fatal): {}", slot, e.message); null }
  }

  private fun signalProgress(phase: IterationPhase, submissionsReceived: Int, submissionsExpected: Int) {
    val parentId = parentTaskId ?: return
    lastProgressSignalAtMs = Workflow.currentTimeMillis()
    val parentStub = Workflow.newExternalWorkflowStub(
      FederatedTaskWorkflow::class.java,
      parentId,
    )
    parentStub.reportIterationProgress(
      IterationProgress(
        iteration = iteration.iterationNumber,
        totalIterations = 0, // parent knows total
        phase = phase,
        submissionsReceived = submissionsReceived,
        submissionsExpected = submissionsExpected,
      )
    )
  }

  // Each signal is a history event in both this workflow and the parent, so mid-FEDERATE
  // updates are throttled; phase transitions always signal via signalProgress directly.
  private fun signalFederateProgress(expected: Int) {
    if (Workflow.currentTimeMillis() - lastProgressSignalAtMs < PROGRESS_SIGNAL_INTERVAL_MS) return
    signalProgress(IterationPhase.FEDERATE, submittedAgents.size, expected)
  }

  private fun setReadyForProposals(allow: Boolean) {
    if (allow) {
      setPopulationIndex(iteration.population.name)
      setAssignableIndex(true)
    } else {
      setAssignableIndex(false)
    }
  }

  override fun propose(proposal: AgentProposal) {
    // The id becomes this agent's upload path, so anything but a plain segment is dropped here:
    // a signal handler must not throw, or the whole iteration stalls.
    if (!ArtifactPaths.isSafeSegment(proposal.agentId)) {
      log.warn("Proposal dropped: agent id is not a safe path segment, iteration=${Workflow.getInfo().workflowId}")
      return
    }
    proposalQueue.put(proposal)
  }

  override fun submit(submission: AgentSubmission) {
    if (!ArtifactPaths.isSafeSegment(submission.agentId)) {
      log.warn("Submission dropped: agent id is not a safe path segment, iteration=${Workflow.getInfo().workflowId}")
      return
    }
    submissionQueue.put(submission)
  }

  override fun abort(abort: AgentAbort) {
    if (errorReports.size >= ERROR_REPORTS_CAP) return
    val isNewAgent = abort.agentId !in failedAgents
    errorReports.add(abort)
    failedAgents.add(abort.agentId)
    val now = Workflow.currentTimeMillis()
    val firstAbort = errorReports.size == 1
    val newAgentEarly = isNewAgent && failedAgents.size <= EAGER_NEW_AGENT_SIGNAL_LIMIT
    val intervalElapsed = now - lastParentSignalAtMs >= PARENT_ERROR_SIGNAL_INTERVAL_MS
    if (firstAbort || newAgentEarly || intervalElapsed) {
      lastParentSignalAtMs = now
      pendingParentSignal = false
      signalParentErrorStats(computeStats())
    } else {
      pendingParentSignal = true
    }
  }

  override fun getAbortStats(): IterationErrorStats = computeStats()

  private fun computeStats(): IterationErrorStats {
    val countsByPhase: Map<ErrorPhase, Int> = errorReports.groupingBy { it.phase }.eachCount()
    val countsByCategory: Map<ErrorCategory, Int> = errorReports.groupingBy { it.category }.eachCount()
    val distinctAgentIds = failedAgents.sorted()
    return IterationErrorStats(
      iteration = iteration.iterationNumber,
      totalReports = errorReports.size,
      distinctFailedAgents = failedAgents.size,
      countsByPhase = countsByPhase,
      countsByCategory = countsByCategory,
      distinctAgentIds = distinctAgentIds,
      warnings = warningCounts,
      diagnostics = mergeFailureCounts(errorReports.map {
        FailureCount.report(it.reason ?: FailureReason.UNKNOWN, it.stage ?: ExecutionStage.UNKNOWN, it.context)
      }),
    )
  }

  private fun signalParentErrorStats(stats: IterationErrorStats) {
    val parentId = parentTaskId ?: return
    val parentStub = Workflow.newExternalWorkflowStub(
      FederatedTaskWorkflow::class.java,
      parentId,
    )
    parentStub.reportIterationAborts(stats)
  }

  override fun agentTask() = AgentTask(
    taskId = iteration.taskId,
    population = iteration.population,
    iterationId = iterationId,
    iterationNumber = iteration.iterationNumber,
    engine = iteration.computation.engine,
    policy = iteration.computation.policy,
    plan = agentPlan,
    state = prepared.agentState,
    storage = iteration.storage,
  )

  override fun getApproval(agentId: String) = AgentProposalUpload(
    path = makeTargetPath(agentId),
    storage = iteration.storage,
  )

  private fun makeTargetPath(agentId: String): String {
    ArtifactPaths.requireSafeSegment(agentId, "agent id")
    return Path.of(iteration.computation.workDir, "$agentId.state").toString()
  }

  private fun prepare(): PreparationResult {
    log.info("Prepare phase: task=${iteration.taskId}, iteration=$iterationId")
    return executor().prepare(
      PreparationArgs(
        taskId = iteration.taskId,
        storage = iteration.storage,
        engine = iteration.computation.engine,
        plan = iteration.computation.serverPlan,
        serverState = iteration.computation.sourceState,
        interState = Path.of(iteration.computation.workDir, "inter.state").toString(),
        agentState = Path.of(iteration.computation.workDir, "agent.state").toString(),
        collectMetrics = iteration.metrics != null,
      )
    )
  }

  private fun finalize(
    aggregatedState: ArtifactReference,
    interState: ArtifactReference
  ): FinalizationResult {
    log.info("Finalize phase: task=${iteration.taskId}, iteration=$iterationId")
    return executor().finalize(
      FinalizationArgs(
        taskId = iteration.taskId,
        storage = iteration.storage,
        engine = iteration.computation.engine,
        plan = iteration.computation.serverPlan,
        aggrState = aggregatedState,
        interState = interState,
        serverState = iteration.targetState,
        collectMetrics = iteration.metrics != null,
      )
    )
  }

  private fun aggregate(submissions: Map<String, AgentSubmission>): AggregationResult {
    log.info("Aggregation phase: submissions=${submissions.size}, task=${iteration.taskId}, iteration=$iterationId")
    return executor().aggregate(
      AggregationArgs(
        taskId = iteration.taskId,
        iterationNumber = iteration.iterationNumber,
        plan = iteration.computation.serverPlan,
        agentStates = ArtifactGroupReference.group(
          prefix = iteration.computation.workDir,
          refs = submissions.map {
            ArtifactReference(
              path = makeTargetPath(it.value.agentId),
              checksum = it.value.checksum
            )
          }
        ),
        aggrState = iteration.targetState,
        engine = iteration.computation.engine,
        storage = iteration.storage,
        collectMetrics = iteration.metrics != null,
      )
    )
  }

  private fun collectProposals(limit: Int): Map<String, AgentProposal> {
    val proposals = mutableMapOf<String, AgentProposal>()
    setReadyForProposals(true)
    log.info("Proposal collection start: target=$limit, task=${iteration.taskId}, iteration=$iterationId")
    while (proposals.size < limit) {
      val proposal = proposalQueue.cancellableTake()
      proposals[proposal.agentId] = proposal
    }

    log.info("Proposal collection finish: task=${iteration.taskId}, iteration=$iterationId")
    setReadyForProposals(false)
    return proposals
  }

  private fun collectSubmissions(proposals: Map<String, AgentProposal>): Map<String, AgentSubmission> {
    val maxSizeMb = proposals.map { it.value.sizeMb }.maxOrNull() ?: 0
    val proposeToSubmitTimeout = Duration.ofSeconds(BASE_TIMEOUT_SECS + 3 * maxSizeMb / AVG_UPLOAD_SPEED_MPS)
    log.debug("Collecting submissions for {} agents with timeout {}", proposals.size, proposeToSubmitTimeout)
    val submissions = mutableMapOf<String, AgentSubmission>()
    while (submissions.size < proposals.size) {
      val submission = submissionQueue.cancellablePoll(proposeToSubmitTimeout)
      if (submission == null) {
        log.debug("Submission collection timed out: collected=${submissions.size}/${proposals.size}, iteration=$iterationId")
        break
      }
      if (submission.agentId !in proposals) {
        log.debug("Submission for agent ${submission.agentId} ignored: not found")
        continue
      }

      submissions[submission.agentId] = submission
      submittedAgents.add(submission.agentId)
      signalFederateProgress(iteration.population.cardinality)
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
    val normalized = if (value.startsWith("/")) value else "/$value"
    val population = SearchAttributeUpdate.valueSet(SearchAttrs.POPULATION, normalized)
    Workflow.upsertTypedSearchAttributes(population)
    log.debug("Index by ${SearchAttrs.POPULATION.name} == '$normalized' ")
  }
}
