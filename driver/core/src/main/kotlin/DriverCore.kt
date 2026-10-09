package org.jetbrains.ifed.driver.core

import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.temporal.api.common.v1.WorkflowExecution
import io.temporal.api.enums.v1.WorkflowExecutionStatus
import io.temporal.api.enums.v1.WorkflowIdReusePolicy
import io.temporal.api.workflowservice.v1.DescribeWorkflowExecutionRequest
import io.temporal.api.workflowservice.v1.DescribeWorkflowExecutionResponse
import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowExecutionAlreadyStarted
import io.temporal.client.WorkflowFailedException
import io.temporal.client.WorkflowNotFoundException
import io.temporal.client.WorkflowOptions
import io.temporal.failure.ApplicationFailure
import io.temporal.failure.ChildWorkflowFailure
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorage
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.artifactStorage.gcp.client.GcsStorageProvider
import org.jetbrains.ifed.assigner.api.http.TaskErrorStats
import org.jetbrains.ifed.driver.api.http.*
import org.jetbrains.ifed.driver.api.temporal.Constants.Companion.DRIVER_TASK_QUEUE
import org.jetbrains.ifed.driver.api.temporal.FederatedTaskWorkflow
import org.jetbrains.ifed.driver.api.temporal.IterationCursor
import org.jetbrains.ifed.driver.api.temporal.IterationProgress
import org.jetbrains.ifed.driver.api.temporal.IterationRecord
import org.jetbrains.ifed.driver.api.temporal.WorkflowTask
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Duration
import java.util.*

class DriverCore(
  private val client: WorkflowClient,
  private val storageSpec: ArtifactStorageSpec,
  private val temporalUiUrl: String? = null,
  private val metricsUiUrl: String? = null,
  private val accessTtl: Duration = Duration.ofMinutes(15),
) : DriverApi, AutoCloseable {
  companion object {
    private val log: Logger = LoggerFactory.getLogger(DriverCore::class.java)
    private const val TASK_WORKFLOW_TYPE = "FederatedTaskWorkflow"
    internal const val TERMINATED_ERROR = "Task was terminated by the server, not cancelled by a caller"

    // A task id the caller's key decides, so the same key reaches the same workflow; hashed, so a
    // key cannot name a task id someone else owns.
    internal fun taskIdForKey(key: String): String {
      val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(StandardCharsets.UTF_8))
      val bytes = ByteBuffer.wrap(digest)
      return UUID(bytes.long, bytes.long).toString()
    }

    // Trackio dashboard link for a task that opted into the trackio backend; space_id stays operator-only (never task input).
    // runName is the task id (trackio run name), so the link deep-links to this task's run, not the whole project.
    internal fun metricsDashboardUrl(baseUrl: String?, backend: String?, project: String?, runName: String): String? {
      if (baseUrl == null || backend != "trackio" || project == null) return null
      val projectParam = URLEncoder.encode(project, StandardCharsets.UTF_8)
      val runParam = URLEncoder.encode(runName, StandardCharsets.UTF_8)
      return "$baseUrl?project=$projectParam&runs=$runParam"
    }
  }

  private val storage: ArtifactStorage

  init {
    GcsStorageProvider.register()
    storage = createArtifactStorage(storageSpec)
  }

  override fun close() {
    storage.close()
  }

  // Validation is the HTTP layer's, and it runs before this is reached, so validation has
  // nothing left to do by the time it gets here.
  override suspend fun validateTask(task: FederatedTask) = Unit

  override suspend fun createTask(task: FederatedTask, idempotencyKey: String?): FederatedTaskStatus {
    val wfTask = WorkflowTask.of(task, storageSpec, accessTtl)
    val keyedId = idempotencyKey?.let { taskIdForKey(it) }
    val execution = try {
      WorkflowClient.start {
        val options = WorkflowOptions.newBuilder()
          .setTaskQueue(DRIVER_TASK_QUEUE)
          .setWorkflowExecutionTimeout(Duration.ofHours(24))
        if (keyedId != null) {
          // REJECT_DUPLICATE covers a retry that arrives after the first task already finished.
          options.setWorkflowId(keyedId)
            .setWorkflowIdReusePolicy(WorkflowIdReusePolicy.WORKFLOW_ID_REUSE_POLICY_REJECT_DUPLICATE)
        }
        client.newWorkflowStub(FederatedTaskWorkflow::class.java, options.build()).execute(wfTask)
      }
    } catch (e: WorkflowExecutionAlreadyStarted) {
      log.info("create for idempotency key resolved to existing task {}", e.execution.workflowId)
      e.execution
    }
    val taskUrl = constructTaskUrl(execution.workflowId, execution.runId)
    return FederatedTaskStatus(
      taskId = execution.workflowId,
      result = null,
      error = null,
      taskUrl = taskUrl,
      metricsUrl = metricsDashboardUrl(metricsUiUrl, task.metrics?.backend, task.metrics?.project, execution.workflowId),
    )
  }

  // Single place defining what counts as a missing workflow (SDK type or raw gRPC NOT_FOUND).
  private fun isNotFound(e: Throwable): Boolean =
    e is WorkflowNotFoundException ||
      (e is StatusRuntimeException && e.status.code == Status.Code.NOT_FOUND)

  private suspend fun describe(taskId: String): DescribeWorkflowExecutionResponse {
    val task = WorkflowExecution.newBuilder().setWorkflowId(taskId).build()
    val request = DescribeWorkflowExecutionRequest.newBuilder()
      .setNamespace(client.options.namespace)
      .setExecution(task)
      .build()
    val service = client.workflowServiceStubs.blockingStub()
    return try {
      withContext(Dispatchers.IO) { service.describeWorkflowExecution(request) }
    } catch (e: WorkflowNotFoundException) {
      log.warn("Federated task with id $taskId not found: $e")
      throw e
    } catch (e: StatusRuntimeException) {
      if (e.status.code != Status.Code.NOT_FOUND) throw e
      // Raw gRPC surfaces a missing workflow as NOT_FOUND; normalize to the SDK type callers catch.
      log.warn("Federated task with id $taskId not found: $e")
      throw WorkflowNotFoundException(task, TASK_WORKFLOW_TYPE, e)
    }
  }

  override suspend fun getTaskAttachment(taskId: String): FederatedTaskAttachment {
    val stub = taskWorkflowStub(taskId)
    val snapshot = withContext(Dispatchers.IO) { stub.getAttachment() }
    val state = snapshot.currentState.takeIf { snapshot.iterationCount == 0L }
    return FederatedTaskAttachment(
      taskId = taskId,
      engine = snapshot.engine,
      iterationCount = snapshot.iterationCount,
      storage = storage.accessStorage,
      currentStatePath = state?.path,
      currentState = state?.let { storage.readAccess(it, accessTtl) },
      requestedIteration = snapshot.requestedIteration,
      completedIteration = snapshot.completedIteration,
      iteration = snapshot.iteration?.takeIf { snapshot.iterationCount == 0L }?.let { sign(it) },
    )
  }

  override suspend fun getTaskStatus(taskId: String): FederatedTaskStatus {
    val description = describe(taskId)
    val status = description.workflowExecutionInfo.status
    log.debug("Workflow status for task {}: {}", taskId, status)
    val runId = description.workflowExecutionInfo.execution.runId
    val taskUrl = constructTaskUrl(taskId, runId)
    // One stub reused for both progress and error-stats queries (two separate Temporal
    // RPCs underneath, but the stub itself is a lightweight client-side handle).
    val workflowStub = client.newWorkflowStub(FederatedTaskWorkflow::class.java, taskId)
    val progress = queryProgress(workflowStub, taskId)
    val errors = queryErrorStats(workflowStub, taskId)
    val latest = queryIterationCursor(workflowStub, taskId)?.latest
    val clientDriven = progress?.totalIterations == 0L
    // A managed task's client has no business fetching intermediate states, and signing is a per-poll cost.
    val iteration = when {
      latest == null -> null
      clientDriven -> sign(latest)
      else -> sign(latest.copy(targetState = null))
    }
    val draft = FederatedTaskStatus(
      taskId = taskId, result = null, error = null, taskUrl = taskUrl, progress = progress, errors = errors,
      iteration = iteration,
    )
    return when (status) {
      WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_CONTINUED_AS_NEW,
      WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_RUNNING -> draft

      WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_COMPLETED -> {
        val stub = client.newUntypedWorkflowStub(taskId)
        try {
          val result = FederatedTaskResult(
            targetState = storage.readAccess(stub.getResult(FederatedTaskResult::class.java).targetState, accessTtl),
            storage = storage.accessStorage
          )
          draft.copy(result = result)
        } catch (e: Exception) {
          draft.copy(error = getResultError(taskId, e))
        }
      }

      // Cancelled/terminated: no getResult (it throws for a closed-by-cancel workflow).
      WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_CANCELED -> draft.copy(cancelled = true)

      WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_TERMINATED ->
        draft.copy(cancelled = true, error = TERMINATED_ERROR)

      WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_FAILED,
      WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_TIMED_OUT ->
        // getResult always throws for FAILED/TIMED_OUT; route the thrown failure detail into error.
        draft.copy(error = failureDetail(taskId))

      WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_UNSPECIFIED,
      WorkflowExecutionStatus.UNRECOGNIZED -> {
        log.error("Unknown workflow status: $status")
        draft.copy(error = "Unknown workflow status: $status")
      }
    }
  }

  // Called only for FAILED/TIMED_OUT, where getResult is guaranteed to throw; surfaces that failure.
  private fun failureDetail(taskId: String): String = try {
    client.newUntypedWorkflowStub(taskId).getResult(FederatedTaskResult::class.java)
    "Task ended in a failed state"
  } catch (e: Exception) {
    getResultError(taskId, e)
  }

  private fun getResultError(taskId: String, e: Exception): String = when (e) {
    is WorkflowFailedException -> {
      val failureMessage = extractDetailedErrorMessage(e)
      log.error("Workflow failed: $failureMessage", e)
      failureMessage
    }
    else -> {
      log.error("Failed to get result for task $taskId: ${e.message}", e)
      "Failed to get result for task $taskId: ${e.message}"
    }
  }

  override suspend fun abortTask(taskId: String, force: Boolean): FederatedTaskStatus {
    // Type-guard: only a FederatedTaskWorkflow may be aborted via this endpoint.
    val info = try {
      describe(taskId).workflowExecutionInfo
    } catch (e: Throwable) {
      if (!isNotFound(e)) throw e
      // Idempotent: an absent task is already gone.
      return FederatedTaskStatus(taskId = taskId, result = null, error = null, cancelled = true)
    }
    if (info.type.name != TASK_WORKFLOW_TYPE) {
      // A non-task id is reported as already-gone, never terminated, and is indistinguishable from an absent task (no oracle).
      return FederatedTaskStatus(taskId = taskId, result = null, error = null, cancelled = true)
    }
    withContext(Dispatchers.IO) {
      val stub = client.newUntypedWorkflowStub(taskId)
      try {
        if (force) stub.terminate("aborted by user") else stub.cancel()
      } catch (e: Throwable) {
        if (!isNotFound(e)) throw e
        log.debug("Task {} already closed or not found on abort (force={}): {}", taskId, force, e.message)
      }
    }
    return try {
      getTaskStatus(taskId)
    } catch (e: WorkflowNotFoundException) {
      log.debug("Task {} gone after abort; reporting cancelled: {}", taskId, e.message)
      FederatedTaskStatus(taskId = taskId, result = null, error = null, cancelled = true)
    }
  }

  override suspend fun getUploads(targets: List<String>): ArtifactUploadResponse {
    val uploadId = UUID.randomUUID().toString()
    val prefix = "uploads/$uploadId/"
    return ArtifactUploadResponse(
      storage = storage.accessStorage,
      uploads = targets.associateWith {
        require(!it.contains("..") && !it.startsWith("/")) { "Invalid upload target: $it" }
        val path = "$prefix$it"
        val uploadUri = storage.writeAccess(path, accessTtl)
        UploadInfo(path = path, uploadUri = uploadUri)
      }
    )
  }

  override suspend fun finishTask(taskId: String, afterIteration: Long): FederatedTaskStatus {
    val stub = taskWorkflowStub(taskId)
    val snapshot = withContext(Dispatchers.IO) { stub.getAttachment() }
    if (snapshot.iterationCount != 0L || snapshot.completedIteration != afterIteration) {
      throw IterationConflictException("Only a session at the expected completed iteration can be finished")
    }
    val status = getTaskStatus(taskId)
    if (status.result != null) return status
    if (status.isFinished()) throw IterationConflictException("The session has already ended without a result")
    val accepted = try {
      withContext(Dispatchers.IO) { stub.finishSession(afterIteration) }
    } catch (e: Exception) {
      val ended = getTaskStatus(taskId)
      if (ended.result != null) return ended
      throw e
    }
    if (!accepted) throw IterationConflictException("The session must be idle with a successful latest iteration")
    return getTaskStatus(taskId)
  }

  // Decided entirely before signalling, so the outcome never depends on signal/query ordering.
  override suspend fun createIteration(taskId: String, spec: FederatedIterationSpec): FederatedIterationStatus {
    val stub = taskWorkflowStub(taskId)
    val after = spec.afterIteration
    val cursor = queryCursor(stub)
    if (after > cursor.completedIteration) {
      throw IterationConflictException(
        "Iteration precondition is ahead of the task: afterIteration=$after, completedIteration=${cursor.completedIteration}"
      )
    }
    val n = after + 1
    if (after < cursor.completedIteration) return sign(historyEntry(stub, taskId, n))
    if (cursor.requestedIteration > cursor.completedIteration) return sign(attached(cursor, n))
    when (describe(taskId).workflowExecutionInfo.status) {
      WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_RUNNING,
      WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_CONTINUED_AS_NEW -> Unit
      else -> throw IterationConflictException("The task has already ended")
    }
    withContext(Dispatchers.IO) { stub.requestIteration(spec) }
    val accepted = queryCursor(stub)
    if (accepted.requestedIteration != n) {
      throw IterationConflictException(
        "Iteration request lost a race: afterIteration=$after, requestedIteration=${accepted.requestedIteration}"
      )
    }
    return sign(attached(accepted, n))
  }

  override suspend fun listIterations(taskId: String, from: Long, limit: Int): List<FederatedIterationStatus> {
    val stub = taskWorkflowStub(taskId)
    val entries = withContext(Dispatchers.IO) { stub.getIterationHistory(from, limit) }
    return coroutineScope { entries.map { async { sign(it) } }.awaitAll() }
  }

  override suspend fun getIteration(taskId: String, iterationNumber: Long): FederatedIterationStatus {
    val stub = taskWorkflowStub(taskId)
    return sign(historyEntry(stub, taskId, iterationNumber))
  }

  override suspend fun cancelIteration(taskId: String, iterationNumber: Long): FederatedIterationStatus {
    val stub = taskWorkflowStub(taskId)
    withContext(Dispatchers.IO) { stub.cancelIteration(iterationNumber) }
    return sign(historyEntry(stub, taskId, iterationNumber))
  }

  private suspend fun taskWorkflowStub(taskId: String): FederatedTaskWorkflow {
    val info = describe(taskId).workflowExecutionInfo
    if (info.type.name != TASK_WORKFLOW_TYPE) throw notFound(taskId, "Federated task with id $taskId not found")
    return client.newWorkflowStub(FederatedTaskWorkflow::class.java, taskId)
  }

  private suspend fun queryCursor(stub: FederatedTaskWorkflow): IterationCursor =
    withContext(Dispatchers.IO) { stub.getIterationCursor() }

  private suspend fun historyEntry(stub: FederatedTaskWorkflow, taskId: String, n: Long): IterationRecord =
    withContext(Dispatchers.IO) { stub.getIterationHistory(n, 1) }
      .firstOrNull { it.iterationNumber == n }
      ?: throw notFound(taskId, "Iteration $n of federated task $taskId not found")

  // A just-accepted iteration has no record yet, hence no accepted checksum; report it as in flight rather than the previous one.
  private fun attached(cursor: IterationCursor, n: Long): IterationRecord =
    cursor.latest?.takeIf { it.iterationNumber == n }
      ?: IterationRecord(n, sourceChecksum = "", targetState = null, error = null)

  private fun notFound(taskId: String, message: String): WorkflowNotFoundException {
    val execution = WorkflowExecution.newBuilder().setWorkflowId(taskId).build()
    val cause = StatusRuntimeException(Status.NOT_FOUND.withDescription(message))
    return WorkflowNotFoundException(execution, TASK_WORKFLOW_TYPE, cause)
  }

  // The only record -> HTTP mapping: the internal storage spec never leaves the driver.
  private suspend fun sign(record: IterationRecord) = FederatedIterationStatus(
    iterationNumber = record.iterationNumber,
    storage = storage.accessStorage,
    sourceChecksum = record.sourceChecksum,
    targetState = record.targetState?.let { storage.readAccess(it, accessTtl) },
    targetReference = record.targetState,
    error = record.error,
  )

  private fun queryIterationCursor(stub: FederatedTaskWorkflow, taskId: String): IterationCursor? {
    return try {
      stub.getIterationCursor()
    } catch (e: Exception) {
      log.debug("Failed to query iteration cursor for task {}: {}", taskId, e.message)
      null
    }
  }

  private fun queryProgress(stub: FederatedTaskWorkflow, taskId: String): TaskProgress? {
    return try {
      val progress = stub.getProgress()
      toTaskProgress(progress)
    } catch (e: Exception) {
      log.warn("Failed to query progress for task {}: {}", taskId, e.message)
      null
    }
  }

  private fun queryErrorStats(stub: FederatedTaskWorkflow, taskId: String): TaskErrorStats? {
    return try {
      stub.getErrorStats()
    } catch (e: Exception) {
      log.debug("Failed to query error stats for task {}: {}", taskId, e.message)
      null
    }
  }

  internal fun toTaskProgress(p: IterationProgress): TaskProgress {
    val phase = p.phase
    val total = p.totalIterations
    // Indeterminate total (client-driven session): no denominator, so no percentage.
    if (total <= 0) return TaskProgress(
      currentIteration = p.iteration,
      totalIterations = total,
      phase = phase,
      submissionsReceived = p.submissionsReceived,
      submissionsExpected = p.submissionsExpected,
      percentage = 0,
    )
    // Equal-weight units, so one agent submission moves the bar exactly as far as one
    // server stage does: each iteration is 3 server stages (PREPARE, AGGREGATE, FINALIZE)
    // plus one unit per expected submission, and INIT is one unit for the whole task.
    // Weights are cumulative within an iteration. Assumes a managed task, whose every
    // iteration shares the task cardinality the parent workflow reports — a client-driven
    // session may vary cardinality per iteration, but it returned above with no percentage.
    val cardinality = p.submissionsExpected.coerceAtLeast(0).toLong()
    val unitsPerIteration = 3L + cardinality
    val totalUnits = 1L + total * unitsPerIteration
    val completedIterations = if (phase == IterationPhase.INIT) 0L else (p.iteration - 1).coerceAtLeast(0)
    val phaseUnits = when (phase) {
      IterationPhase.INIT -> 0L
      IterationPhase.PREPARE -> 0L
      // 1 unit for PREPARE being done, then one per submission in.
      IterationPhase.FEDERATE -> 1L + p.submissionsReceived.coerceIn(0, cardinality.toInt())
      IterationPhase.AGGREGATE -> 1L + cardinality
      // The last iteration's FINALIZE has no completion signal to follow, so it claims the
      // iteration's remaining unit to land on 100%.
      IterationPhase.FINALIZE -> if (p.iteration == total) unitsPerIteration else 2L + cardinality
    }
    val pastInit = if (phase != IterationPhase.INIT) 1L else 0L
    val currentUnits = pastInit + completedIterations * unitsPerIteration + phaseUnits
    val percentage = if (totalUnits > 0) (currentUnits * 100 / totalUnits).toInt().coerceIn(0, 100) else 0
    return TaskProgress(
      currentIteration = p.iteration,
      totalIterations = p.totalIterations,
      phase = phase,
      submissionsReceived = p.submissionsReceived,
      submissionsExpected = p.submissionsExpected,
      percentage = percentage,
    )
  }

  private fun extractDetailedErrorMessage(e: WorkflowFailedException): String {
    var current: Throwable? = e
    var originalException: Throwable? = null
    while (current != null) {
      when (current) {
        is ApplicationFailure -> {
          val innerCause = current.cause
          if (innerCause != null && innerCause !is ApplicationFailure) {
            originalException = innerCause
            break
          }
          val msg = current.originalMessage
          if (!msg.isNullOrEmpty() && msg != "Activity task failed") {
            originalException = current
            break
          }
        }

        is ChildWorkflowFailure -> {
          val msg = current.cause?.message ?: current.message
          if (!msg.isNullOrEmpty() && !msg.contains("Activity task failed")) {
            originalException = current.cause ?: current
          }
        }
      }
      current = current.cause
    }
    val error = originalException ?: e.cause ?: e
    return error.message ?: error.toString()
  }

  private fun constructTaskUrl(workflowId: String, runId: String): String? {
    if (temporalUiUrl == null) {
      return null
    }
    val namespace = client.options.namespace
    return "$temporalUiUrl/namespaces/$namespace/workflows/$workflowId/$runId"
  }
}
