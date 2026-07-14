package org.jetbrains.ifed.driver.core

import com.fasterxml.jackson.databind.ObjectMapper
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
import io.temporal.client.WorkflowUpdateException
import io.temporal.failure.ApplicationFailure
import io.temporal.failure.ChildWorkflowFailure
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorage
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.artifactStorage.gcp.client.GcsStorageProvider
import org.jetbrains.ifed.assigner.api.http.TaskErrorStats
import org.jetbrains.ifed.common.serialize.jsonMapper
import org.jetbrains.ifed.driver.api.http.*
import org.jetbrains.ifed.driver.api.temporal.Constants.Companion.DRIVER_TASK_QUEUE
import org.jetbrains.ifed.driver.api.temporal.CompleteRequest
import org.jetbrains.ifed.driver.api.temporal.FederatedTaskWorkflow
import org.jetbrains.ifed.driver.api.temporal.IterationProgress
import org.jetbrains.ifed.driver.api.temporal.RoundManifest
import org.jetbrains.ifed.driver.api.temporal.RoundSubmission
import org.jetbrains.ifed.driver.api.temporal.WorkflowTask
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.time.Duration
import java.util.*

class DriverCore(
  private val client: WorkflowClient,
  private val storageSpec: ArtifactStorageSpec,
  private val temporalUiUrl: String? = null,
  private val accessTtl: Duration = Duration.ofMinutes(15),
) : DriverApi, AutoCloseable {
  companion object {
    private val log: Logger = LoggerFactory.getLogger(DriverCore::class.java)
    private const val TASK_WORKFLOW_TYPE = "FederatedTaskWorkflow"
    private val TASK_ID_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")
    private val RUN_TIMEOUT: Duration = Duration.ofHours(24)
  }

  private val storage: ArtifactStorage
  private val manifestMapper: ObjectMapper = jsonMapper()

  init {
    GcsStorageProvider.register()
    storage = createArtifactStorage(storageSpec)
  }

  override fun close() {
    storage.close()
  }

  override suspend fun createTask(task: FederatedTask): FederatedTaskStatus {
    val wfTask = WorkflowTask.of(task, storageSpec, accessTtl)
    val requestedId = task.taskId
    require(requestedId == null || TASK_ID_REGEX.matches(requestedId)) { "Invalid taskId: $requestedId" }

    val builder = WorkflowOptions.newBuilder().setTaskQueue(DRIVER_TASK_QUEUE)
    // An unbounded (interactive, iterationCount==null) task carries NEITHER an execution timeout
    // (which spans all continue-as-new runs) NOR a per-run timeout. A legitimately long-lived
    // session may idle between rounds for longer than any fixed wall-clock bound, and history-based
    // continue-as-new does not reset a per-run timer for a low-history idle task — so a per-run
    // timeout would force-fail (and mis-report as timed-out rather than IDLE_DEADLINE_EXCEEDED) the
    // exact use case unbounded tasks exist for. Liveness for unbounded tasks is governed by
    // idleDeadline (the between-rounds gap) and roundInputTimeout (the per-round wait).
    if (task.iterationCount != null) {
      builder.setWorkflowExecutionTimeout(RUN_TIMEOUT)
      builder.setWorkflowRunTimeout(RUN_TIMEOUT)
    }
    if (requestedId != null) {
      builder.setWorkflowId(requestedId)
        .setWorkflowIdReusePolicy(WorkflowIdReusePolicy.WORKFLOW_ID_REUSE_POLICY_REJECT_DUPLICATE)
    }
    val options = builder.build()
    return try {
      val execution = WorkflowClient.start {
        client.newWorkflowStub(FederatedTaskWorkflow::class.java, options).execute(wfTask)
      }
      FederatedTaskStatus(
        taskId = execution.workflowId,
        result = null,
        error = null,
        taskUrl = constructTaskUrl(execution.workflowId, execution.runId),
        state = TaskState.STARTING,
      )
    } catch (e: WorkflowExecutionAlreadyStarted) {
      // Idempotent create: the same client-generated id already exists -> return its current status.
      log.info("Task {} already exists; returning current status", requestedId)
      getTaskStatus(requestedId!!)
    }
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
    val stateQuery = queryTaskState(workflowStub, taskId) // null for pre-lifecycle workflows
    val draft = FederatedTaskStatus(
      taskId = taskId, result = null, error = null, taskUrl = taskUrl, progress = progress, errors = errors,
      state = stateQuery,
    )
    return when (status) {
      WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_CONTINUED_AS_NEW,
      WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_RUNNING -> draft

      WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_COMPLETED -> {
        val stub = client.newUntypedWorkflowStub(taskId)
        try {
          // A completion before the first round returns null (no-result success).
          val raw = stub.getResult(FederatedTaskResult::class.java)
          if (raw == null) {
            draft.copy(state = stateQuery ?: TaskState.SUCCEEDED)
          } else {
            draft.copy(
              result = FederatedTaskResult(
                targetState = storage.readAccess(raw.targetState, accessTtl),
                storage = storage.accessStorage,
              ),
              state = stateQuery ?: TaskState.SUCCEEDED,
            )
          }
        } catch (e: Exception) {
          draft.copy(error = getResultError(taskId, e), state = stateQuery ?: TaskState.FAILED)
        }
      }

      // Cancelled/terminated: no getResult (it throws for a closed-by-cancel workflow).
      WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_CANCELED,
      WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_TERMINATED ->
        draft.copy(cancelled = true, state = TaskState.CANCELLED)

      WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_FAILED,
      WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_TIMED_OUT ->
        // getResult always throws for FAILED/TIMED_OUT; route the thrown failure detail into error.
        draft.copy(error = failureDetail(taskId), state = stateQuery ?: TaskState.FAILED)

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

  override suspend fun submitRound(taskId: String, input: RoundInputRequest) {
    val stub = client.newWorkflowStub(FederatedTaskWorkflow::class.java, taskId)
    withContext(Dispatchers.IO) {
      try {
        stub.submitRound(RoundSubmission(input.iteration, input.path, input.checksum, input.useInit))
      } catch (e: WorkflowUpdateException) {
        val code = extractRejectionCode(e)
        // Idempotent replay: cross-run idempotency rides on round numbers, not a Temporal updateId
        // (which would not survive continue-as-new). The validator rejects a resubmit of an
        // already-finalized round as ALREADY_FINALIZED; here it is replayed as success when the
        // durable manifest for that round still exists.
        if (code == "ALREADY_FINALIZED" && roundManifest(taskId, input.iteration) != null) {
          log.debug("Round {} of task {} already finalized; treating resubmit as idempotent success", input.iteration, taskId)
          return@withContext
        }
        throw RoundRejectedException(code, e.message ?: code)
      }
    }
  }

  override suspend fun getRound(taskId: String, iteration: Long): RoundStatusResponse {
    val manifest = roundManifest(taskId, iteration)
      ?: return RoundStatusResponse(iteration = iteration, ready = false, storage = null, targetState = null)
    if (manifest.expiresAtEpochMs < System.currentTimeMillis()) {
      // Real clock is fine here: getRound runs outside the deterministic workflow.
      throw RoundResultExpiredException(iteration, "Round $iteration result expired")
    }
    val ref = ArtifactReference(manifest.path, manifest.checksum)
    return RoundStatusResponse(
      iteration = iteration,
      ready = true,
      storage = storage.accessStorage,
      targetState = storage.readAccess(ref, accessTtl),
      expiresAt = manifest.expiresAtEpochMs,
    )
  }

  // The workflow validator carries its rejection reason as a "[CODE] ..." message prefix (the
  // ApplicationFailure.type is not preserved across a validator rejection).
  private val REJECTION_CODE_REGEX = Regex("\\[([A-Z0-9_]+)]")

  private fun extractRejectionCode(e: Throwable): String {
    val message = generateSequence(e) { it.cause }.mapNotNull { it.message }.firstOrNull { REJECTION_CODE_REGEX.containsMatchIn(it) }
    return message?.let { REJECTION_CODE_REGEX.find(it)?.groupValues?.get(1) } ?: "OUT_OF_ORDER"
  }

  /** Reads a durable round manifest (survives continue-as-new + completion); null if absent. */
  private suspend fun roundManifest(taskId: String, iteration: Long): RoundManifest? {
    val ref = ArtifactReference("tasks/$taskId/rounds/$iteration.json", "") // empty checksum: read without verify
    return try {
      withContext(Dispatchers.IO) {
        storage.read(ref).use { manifestMapper.readValue(it, RoundManifest::class.java) }
      }
    } catch (e: Exception) {
      null // missing manifest -> not ready
    }
  }

  override suspend fun completeTask(taskId: String): FederatedTaskStatus {
    val stub = client.newWorkflowStub(FederatedTaskWorkflow::class.java, taskId)
    withContext(Dispatchers.IO) {
      try {
        stub.complete(CompleteRequest(force = false))
      } catch (e: Throwable) {
        // Completing an already-finished task is a no-op, not an error.
        if (!isNotFound(e)) throw e
        log.debug("Task {} already closed on complete: {}", taskId, e.message)
      }
    }
    return getTaskStatus(taskId)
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

  private fun queryTaskState(stub: FederatedTaskWorkflow, taskId: String): TaskState? {
    return try {
      stub.getTaskState()
    } catch (e: Exception) {
      // Pre-lifecycle workflows don't expose getTaskState; treat as unknown.
      log.debug("Failed to query task state for task {}: {}", taskId, e.message)
      null
    }
  }

  internal fun toTaskProgress(p: IterationProgress): TaskProgress {
    val phase = p.phase
    val total = p.totalIterations
    // Unbounded task (totalIterations <= 0): the total and percentage are indeterminate.
    if (total <= 0) {
      return TaskProgress(
        currentIteration = p.iteration,
        totalIterations = null,
        phase = phase,
        submissionsReceived = p.submissionsReceived,
        submissionsExpected = p.submissionsExpected,
        percentage = null,
      )
    }
    // Per-iteration weight budget = 5: PREPARE start at 0, FEDERATE start at 1 (after
    // PREPARE), FEDERATE complete at 3 (1 + 2 for federate work), AGGREGATE start at 3.5,
    // FINALIZE start at 4, iteration end at 5. Plus 1 for INIT. Cumulative within phase
    // means each phase boundary advances the bar — fixes the dead PREPARE→FEDERATE jump.
    val totalWeight = 1.0 + total * 5.0
    val completedIterations = if (phase == IterationPhase.INIT) 0L else p.iteration - 1
    val currentPhaseWeight = when (phase) {
      IterationPhase.INIT -> 0.0
      IterationPhase.PREPARE -> 0.0
      IterationPhase.FEDERATE -> {
        // 1.0 cumulative for entering FEDERATE (PREPARE done) + up to 2.0 for submissions.
        1.0 + (if (p.submissionsExpected > 0) 2.0 * p.submissionsReceived / p.submissionsExpected else 0.0)
      }
      IterationPhase.AGGREGATE -> 3.5
      IterationPhase.FINALIZE -> if (p.iteration == total) 5.0 else 4.0
    }
    val pastInit = if (phase != IterationPhase.INIT) 1.0 else 0.0
    val currentWeight = pastInit + completedIterations * 5.0 + currentPhaseWeight
    val percentage = if (totalWeight > 0) (currentWeight / totalWeight * 100).toInt().coerceIn(0, 100) else 0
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
