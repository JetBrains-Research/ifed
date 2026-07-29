package org.jetbrains.ifed.driver.core

import io.temporal.failure.ApplicationFailure
import io.temporal.failure.CanceledFailure
import io.temporal.failure.ChildWorkflowFailure
import io.temporal.failure.TemporalFailure
import io.temporal.workflow.Async
import io.temporal.workflow.CancellationScope
import io.temporal.workflow.ChildWorkflowOptions
import io.temporal.workflow.Promise
import io.temporal.workflow.Workflow
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.assigner.api.http.ErrorCategory
import org.jetbrains.ifed.assigner.api.http.ErrorPhase
import org.jetbrains.ifed.assigner.api.http.IterationErrorStats
import org.jetbrains.ifed.assigner.api.http.TaskErrorStats
import org.jetbrains.ifed.driver.api.http.FederatedIterationResult
import org.jetbrains.ifed.driver.api.http.FederatedIterationSpec
import org.jetbrains.ifed.driver.api.http.FederatedIterationStatus
import org.jetbrains.ifed.driver.api.http.FederatedTaskResult
import org.jetbrains.ifed.driver.api.http.IterationCursor
import org.jetbrains.ifed.driver.api.http.IterationPhase
import org.jetbrains.ifed.driver.api.temporal.*
import org.jetbrains.ifed.executor.api.InitArgs
import org.jetbrains.ifed.meter.api.temporal.FinishArgs
import java.nio.file.Path
import java.time.Duration

internal data class IterationRecord(
  val iterationNumber: Long,
  val iterationId: String,
  val sourceChecksum: String, // from the accepted spec, so a caller can tell whose spec ran
  val targetState: ArtifactReference?, // null = still running, or failed
  val error: String?, // null = not failed
)

class FederatedTaskWorkflowImpl : FederatedTaskWorkflow {
  private class IterationInput(
    val sourceState: ArtifactReference,
    val cardinality: Int,
  )

  private class StartedIteration(
    val iterationId: String,
    val result: Promise<FederatedIterationResult>,
    val scope: CancellationScope,
  )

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

  private var clientDriven = false
  private var requestedIteration = 0L
  private var completedIteration = 0L
  private var pending: FederatedIterationSpec? = null
  private val records = mutableListOf<IterationRecord>()
  private var taskStorage: ArtifactStorageSpec? = null
  private var iterationScope: CancellationScope? = null
  private var cancelledIteration = 0L // 0 = the in-flight iteration was not cancelled by the client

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

  override fun requestIteration(spec: FederatedIterationSpec) {
    if (!clientDriven) {
      log.warn("Iteration request on a task that is not client-driven: after={}", spec.afterIteration)
      return
    }
    if (spec.afterIteration != completedIteration) return // stale, or ahead of the server
    if (requestedIteration > completedIteration) return // an iteration is queued or in flight
    requestedIteration = completedIteration + 1
    pending = spec
  }

  override fun cancelIteration(iterationNumber: Long) {
    if (!clientDriven) {
      log.warn("Iteration cancel on a task that is not client-driven: n={}", iterationNumber)
      return
    }
    if (iterationNumber != requestedIteration || requestedIteration <= completedIteration) {
      log.warn(
        "Iteration cancel ignored, not in flight: n={}, requested={}, completed={}",
        iterationNumber, requestedIteration, completedIteration,
      )
      return
    }
    cancelledIteration = iterationNumber
    // Cancels only the child's own scope, so the session itself keeps running.
    iterationScope?.cancel("cancelled by client")
  }

  override fun getIterationCursor() = IterationCursor(
    requestedIteration,
    completedIteration,
    records.lastOrNull()?.let { statusOf(it) },
  )

  override fun getIterationHistory(from: Long, limit: Int): List<FederatedIterationStatus> =
    records.filter { it.iterationNumber >= from }
      .take(limit.coerceAtLeast(0))
      .mapNotNull { statusOf(it) }

  // Unsigned: a query handler cannot sign. Null while execute() has not set the storage yet.
  private fun statusOf(record: IterationRecord): FederatedIterationStatus? {
    val storage = taskStorage ?: return null
    return FederatedIterationStatus(
      record.iterationNumber, record.iterationId, storage, record.sourceChecksum, record.targetState, record.error,
    )
  }

  override fun execute(task: WorkflowTask): FederatedTaskResult {
    requireNotNull(task.storage) { "Storage must be configured by the server" }
    val taskId = Workflow.getInfo().workflowId
    val taskDir = Path.of(task.workDir, taskId)
    val tmpDir = taskDir.resolve("tmp")
    val iterations = tmpDir.resolve("iterations")
    taskStorage = task.storage
    clientDriven = task.iterationCount == 0L
    progress = IterationProgress(
      iteration = 0,
      totalIterations = task.iterationCount,
      phase = IterationPhase.INIT,
      submissionsReceived = 0,
      submissionsExpected = 0,
    )
    var currentState: ArtifactReference? =
      if (clientDriven) null else getInitState(task, taskId, tmpDir)
    log.info("Task execution: task=$taskId")
    try {
      while (true) {
        val input = nextInput(task, currentState) ?: break
        val n = completedIteration + 1
        log.info("Iteration start: index=$n, task=$taskId")
        // Reset phase + submission counters so percentage doesn't briefly spike to
        // the previous iteration's FINALIZE weight before the new iteration's
        // PREPARE signal arrives (which would make the bar jump up then back down).
        progress = progress.copy(
          iteration = n,
          phase = IterationPhase.PREPARE,
          submissionsReceived = 0,
          submissionsExpected = 0,
        )
        val started = runIteration(task, taskId, taskDir, iterations, n, input)
        iterationScope = started.scope
        // A cancel that landed before the child existed had no scope to act on.
        if (cancelledIteration == n) started.scope.cancel("cancelled by client")
        records.add(
          IterationRecord(n, started.iterationId, input.sourceState.checksum, targetState = null, error = null)
        )
        var result: FederatedIterationResult? = null
        var error: String? = null
        try {
          result = started.result.get()
        } catch (e: ChildWorkflowFailure) {
          error = containIterationFailure(e, n, taskId)
        } catch (e: CanceledFailure) {
          error = containIterationFailure(e, n, taskId)
        }
        records[records.lastIndex] =
          IterationRecord(n, started.iterationId, input.sourceState.checksum, result?.targetState, error)
        completedIteration = n
        if (result != null) currentState = result.targetState
        iterationScope = null
        cancelledIteration = 0
        log.info("Iteration completed: index=$n, task=$taskId")
      }

      log.info("Task completed: task=$taskId")
      val targetState = currentState
        ?: throw ApplicationFailure.newNonRetryableFailure("no iteration completed successfully", "EmptySession")
      return FederatedTaskResult(targetState = targetState, storage = task.storage)
    } catch (e: Exception) {
      // Direct cause only: a cancel landing while a child is in flight arrives as ChildWorkflowFailure.
      val cancelled = e is CanceledFailure || e.cause is CanceledFailure
      val detail = causeMessage(e, e::class.java.simpleName)
      failTrailingRecord(if (cancelled) "task cancelled" else "task failed: $detail")
      throw e
    } finally {
      finishMetrics(task, taskId)
    }
  }

  // A client cancel is contained as a finished iteration; everything else keeps the propagate-or-record split.
  private fun containIterationFailure(e: TemporalFailure, n: Long, taskId: String): String {
    if (clientDriven && cancelledIteration == n) {
      log.warn("Iteration cancelled by client: n={}, task={}", n, taskId)
      return "cancelled by client"
    }
    // Discriminate on the direct cause only: a non-force stop also surfaces as ChildWorkflowFailure.
    if (!clientDriven || e is CanceledFailure || e.cause is CanceledFailure) throw e
    log.warn("Iteration failed: n={}, task={}, error={}", n, taskId, e.cause?.message)
    return causeMessage(e, "iteration failed")
  }

  // Temporal's wrapper messages render the executor worker's host and pid, so only inner causes may be surfaced.
  private fun causeMessage(e: Throwable, fallback: String): String {
    var current: Throwable? = e
    var best: String? = null
    while (current != null) {
      val msg = when (current) {
        is ApplicationFailure -> current.originalMessage
        is TemporalFailure -> null
        else -> current.message
      }
      if (isClientSafe(msg)) best = msg
      current = current.cause
    }
    return best ?: fallback
  }

  private fun isClientSafe(msg: String?): Boolean =
    !msg.isNullOrBlank() && msg != "Activity task failed" &&
      !msg.contains("identity=") && !msg.contains("scheduledEventId=")

  // Local state only, no command, so it still runs when the session is cancelled mid-iteration.
  private fun failTrailingRecord(reason: String) {
    val last = records.lastOrNull() ?: return
    if (last.targetState != null || last.error != null) return
    records[records.size - 1] = last.copy(error = reason)
  }

  // Managed is bound by iterationCount and threads the previous result; client-driven parks for a request.
  private fun nextInput(task: WorkflowTask, currentState: ArtifactReference?): IterationInput? {
    if (!clientDriven) {
      if (completedIteration >= task.iterationCount) return null
      return IterationInput(currentState!!, task.population.cardinality)
    }
    Workflow.await { pending != null }
    val spec = pending!!
    pending = null
    return IterationInput(spec.sourceState, spec.cardinality ?: task.population.cardinality)
  }

  private fun runIteration(
    task: WorkflowTask,
    taskId: String,
    taskDir: Path,
    iterations: Path,
    n: Long,
    input: IterationInput,
  ): StartedIteration {
    val iterationWorkDir = iterations.resolve(n.toString())
    val iterationWorkflow = Workflow.newChildWorkflowStub(
      FederatedIterationWorkflow::class.java,
      ChildWorkflowOptions.newBuilder()
        .setWorkflowExecutionTimeout(Duration.ofHours(24))
        .build()
    )
    val targetDir = if (n == task.iterationCount) taskDir else iterationWorkDir
    val targetPath = targetDir.resolve("result.state")
    val iterationComputation = WorkflowComputation(
      engine = task.engine,
      workDir = iterationWorkDir.toString(),
      serverPlan = task.serverPlan,
      agentPlan = task.agentPlan,
      sourceState = input.sourceState,
      policy = task.policy,
    )

    val iteration = WorkflowIteration(
      taskId = taskId,
      iterationNumber = n,
      population = task.population.copy(cardinality = input.cardinality),
      computation = iterationComputation,
      storage = task.storage,
      targetState = targetPath.toString(),
      accessTtl = task.accessTtl,
      metrics = task.metrics,
    )
    var promise: Promise<FederatedIterationResult>? = null
    var iterationId = ""
    // The child gets its own scope so one iteration can be cancelled without cancelling the session.
    val scope = Workflow.newCancellationScope(Runnable {
      promise = Async.function({ it: WorkflowIteration -> iterationWorkflow.execute(it) }, iteration)
      // Resolves once the child has started, so the id is always real.
      iterationId = Workflow.getWorkflowExecution(iterationWorkflow).get().workflowId
    })
    scope.run()
    return StartedIteration(iterationId, promise!!, scope)
  }

  private fun finishMetrics(task: WorkflowTask, taskId: String) {
    val metrics = task.metrics ?: return
    if (metrics.backend == "stdout") return
    try {
      // Detached scope: a plain finally can't schedule an activity after cancellation.
      Workflow.newDetachedCancellationScope {
        metricsStub(bestEffort = true).finish(
          FinishArgs(
            project = metrics.project,
            runName = taskId,
            backend = metrics.backend,
          )
        )
      }.run()
    } catch (e: Exception) {
      log.warn("task finish failed (non-fatal): {}", e.message)
    }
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
