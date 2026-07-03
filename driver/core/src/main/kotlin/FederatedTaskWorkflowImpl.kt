package org.jetbrains.ifed.driver.core

import io.temporal.failure.ApplicationFailure
import io.temporal.workflow.ChildWorkflowOptions
import io.temporal.workflow.Workflow
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.assigner.api.http.ErrorCategory
import org.jetbrains.ifed.assigner.api.http.ErrorPhase
import org.jetbrains.ifed.assigner.api.http.IterationErrorStats
import org.jetbrains.ifed.assigner.api.http.TaskErrorStats
import org.jetbrains.ifed.driver.api.http.FederatedTaskResult
import org.jetbrains.ifed.driver.api.http.IterationPhase
import org.jetbrains.ifed.driver.api.temporal.*
import org.jetbrains.ifed.executor.api.InitArgs
import java.nio.file.Path
import java.time.Duration

class FederatedTaskWorkflowImpl : FederatedTaskWorkflow {
  companion object {
    private val log = Workflow.getLogger(FederatedTaskWorkflowImpl::class.java)
  }

  private var progress: IterationProgress = IterationProgress(
    iteration = 0,
    totalIterations = 0,
    phase = IterationPhase.INIT,
    submissionsReceived = 0,
    submissionsExpected = 0,
  )

  private val iterationErrorStats = mutableMapOf<Long, IterationErrorStats>()

  // Interactive-task state: client-submitted inputs and per-iteration results.
  private val roundInputs = mutableMapOf<Long, RoundInput>()
  private val roundResults = mutableMapOf<Long, ArtifactReference>()
  private var completeRequested = false

  override fun submitRoundInput(input: RoundInput) {
    if (input.iteration < 1) {
      log.debug("Dropping round input with invalid iteration {}", input.iteration)
      return
    }
    // First write wins: a retried client POST must not swap an input the
    // workflow may already be consuming.
    roundInputs.putIfAbsent(input.iteration, input)
  }

  override fun completeTask() {
    completeRequested = true
  }

  override fun getRound(iteration: Long): RoundResultInfo {
    val ref = roundResults[iteration]
      ?: return RoundResultInfo(iteration = iteration, ready = false, path = "", checksum = "")
    return RoundResultInfo(iteration = iteration, ready = true, path = ref.path, checksum = ref.checksum)
  }

  override fun getProgress(): IterationProgress = progress

  override fun reportIterationProgress(progress: IterationProgress) {
    if (progress.iteration != this.progress.iteration) {
      log.debug("Dropping stale progress signal: expected iteration={}, got={}", this.progress.iteration, progress.iteration)
      return
    }
    if (progress.submissionsReceived < 0 || progress.submissionsExpected < 0 ||
      (progress.submissionsExpected > 0 && progress.submissionsReceived > progress.submissionsExpected)) {
      log.debug("Dropping invalid progress signal: submissionsReceived={}, submissionsExpected={}", progress.submissionsReceived, progress.submissionsExpected)
      return
    }
    this.progress = progress.copy(totalIterations = this.progress.totalIterations)
  }

  override fun reportIterationAborts(stats: IterationErrorStats) {
    iterationErrorStats[stats.iteration] = stats
  }

  override fun getErrorStats(): TaskErrorStats {
    val perIteration = iterationErrorStats.values.sortedBy { it.iteration }
    val totalReports = perIteration.sumOf { it.totalReports }
    val failedAgents: Set<String> = perIteration.flatMap { it.distinctAgentIds }.toSet()
    val countsByPhase: Map<ErrorPhase, Int> = ErrorPhase.entries.associateWith { phase ->
      perIteration.sumOf { it.countsByPhase[phase] ?: 0 }
    }.filterValues { it > 0 }
    val countsByCategory: Map<ErrorCategory, Int> = ErrorCategory.entries.associateWith { cat ->
      perIteration.sumOf { it.countsByCategory[cat] ?: 0 }
    }.filterValues { it > 0 }
    return TaskErrorStats(
      totalReports = totalReports,
      totalFailedAgents = failedAgents.size,
      countsByPhase = countsByPhase,
      countsByCategory = countsByCategory,
      perIteration = perIteration,
    )
  }

  override fun execute(task: WorkflowTask): FederatedTaskResult {
    requireNotNull(task.storage) { "Storage must be configured by the server" }
    val taskId = Workflow.getInfo().workflowId
    val taskDir = Path.of(task.workDir, taskId)
    val tmpDir = taskDir.resolve("tmp")
    progress = IterationProgress(
      iteration = 0,
      totalIterations = task.iterationCount,
      phase = IterationPhase.INIT,
      submissionsReceived = 0,
      submissionsExpected = 0,
    )
    // Interactive tasks receive every iteration's input from the client;
    // non-interactive tasks derive it from sourceState/init once, up front.
    var currentState: ArtifactReference? = if (task.interactive) null else getInitState(task, taskId, tmpDir)
    log.info("Task execution: task=$taskId, interactive=${task.interactive}")
    for (i in 1..task.iterationCount) {
      if (task.interactive) {
        val received = Workflow.await(task.roundInputTimeout) {
          roundInputs.containsKey(i) || completeRequested
        }
        if (completeRequested) {
          log.info("Task completion requested by client after ${i - 1} iteration(s): task=$taskId")
          break
        }
        if (!received) {
          throw ApplicationFailure.newFailure(
            "Timed out waiting for the round input of iteration $i after ${task.roundInputTimeout}",
            "RoundInputTimeout",
          )
        }
        val input = roundInputs.getValue(i)
        currentState = if (input.useInit) {
          require(i == 1L) { "useInit is only valid on iteration 1, got iteration $i" }
          getInitState(task, taskId, tmpDir)
        } else {
          ArtifactReference(input.path, input.checksum)
        }
      }
      log.info("Iteration start: index=$i, task=$taskId")
      // Reset phase + submission counters so percentage doesn't briefly spike to
      // the previous iteration's FINALIZE weight before the new iteration's
      // PREPARE signal arrives (which would make the bar jump up then back down).
      progress = progress.copy(
        iteration = i,
        phase = IterationPhase.PREPARE,
        submissionsReceived = 0,
        submissionsExpected = 0,
      )
      val iterationWorkDir = tmpDir.resolve("iterations").resolve(i.toString())
      val iterationWorkflow = Workflow.newChildWorkflowStub(
        FederatedIterationWorkflow::class.java,
        ChildWorkflowOptions.newBuilder()
          .setWorkflowExecutionTimeout(Duration.ofHours(24))
          .build()
      )
      val targetDir = if (i == task.iterationCount) taskDir else iterationWorkDir
      val targetPath = targetDir.resolve("result.state")
      val iterationComputation = WorkflowComputation(
        engine = task.engine,
        workDir = iterationWorkDir.toString(),
        serverPlan = task.serverPlan,
        agentPlan = task.agentPlan,
        // Non-null here: interactive iterations assign it from the round
        // input above; non-interactive tasks assign it before the loop.
        sourceState = currentState!!,
        policy = task.policy,
      )

      val iterationResult = iterationWorkflow.execute(
        WorkflowIteration(
          taskId = taskId,
          iterationNumber = i,
          population = task.population,
          computation = iterationComputation,
          storage = task.storage,
          targetState = targetPath.toString(),
          accessTtl = task.accessTtl,
        )
      )

      currentState = iterationResult.targetState
      if (task.interactive) {
        roundResults[i] = iterationResult.targetState
      }
      log.info("Iteration completed: index=$i, task=$taskId")
    }

    val resultState = currentState ?: throw ApplicationFailure.newFailure(
      "Interactive task was completed before any iteration ran",
      "NoIterations",
    )
    log.info("Task completed: task=$taskId")
    return FederatedTaskResult(targetState = resultState, storage = task.storage)
  }

  private fun getInitState(task: WorkflowTask, taskId: String, tmpDir: Path): ArtifactReference {
    val sourceState = task.sourceState
    if (sourceState != null) {
      log.info("Init state will be used from task spec: task=$taskId, path=${sourceState.path}")
      return sourceState
    }

    log.info("Init state will be computed from plan: task=$taskId")
    val result = executor().init(
      InitArgs(
        taskId = taskId,
        storage = task.storage,
        engine = task.engine,
        plan = task.serverPlan,
        agentPlan = task.agentPlan,
        serverState = tmpDir.resolve("init.state").toString(),
      )
    )

    log.debug("Init phase completed: {}", result.serverState)
    return result.serverState
  }
}
