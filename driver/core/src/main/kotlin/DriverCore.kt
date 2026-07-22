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
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorage
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.artifactStorage.gcp.client.GcsStorageProvider
import org.jetbrains.ifed.assigner.api.http.TaskErrorStats
import org.jetbrains.ifed.driver.api.http.*
import org.jetbrains.ifed.driver.api.temporal.Constants.Companion.DRIVER_TASK_QUEUE
import org.jetbrains.ifed.driver.api.temporal.FederatedTaskWorkflow
import org.jetbrains.ifed.driver.api.temporal.IterationProgress
import org.jetbrains.ifed.driver.api.temporal.WorkflowTask
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.*

class DriverCore(
  private val client: WorkflowClient,
  private val storageSpec: ArtifactStorageSpec,
  private val temporalUiUrl: String? = null,
  private val metricsUiUrl: String? = null,
  private val accessTtl: Duration = Duration.ofMinutes(15),
  private val workDir: String = "",
) : DriverApi, AutoCloseable {
  companion object {
    private val log: Logger = LoggerFactory.getLogger(DriverCore::class.java)
    private const val TASK_WORKFLOW_TYPE = "FederatedTaskWorkflow"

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

  override suspend fun createTask(task: FederatedTask): FederatedTaskStatus {
    val explicitId = task.taskId ?: return startTask(task, workflowId = null) // today's auto-id path
    validateTaskId(explicitId) // authoritative — reached by both the sim (in-process) and remote paths
    return try {
      startTask(task, workflowId = explicitId)
    } catch (e: WorkflowExecutionAlreadyStarted) {
      log.info("Task {} already exists; reusing", explicitId)
      getTaskStatus(explicitId).copy(reused = true)
    } catch (e: StatusRuntimeException) {
      if (e.status.code != Status.Code.ALREADY_EXISTS) throw e
      log.info("Task {} already exists; reusing", explicitId)
      getTaskStatus(explicitId).copy(reused = true)
    }
  }

  private suspend fun startTask(task: FederatedTask, workflowId: String?): FederatedTaskStatus {
    val wfTask = WorkflowTask.of(task, storageSpec, accessTtl, workDir)
    val execution = WorkflowClient.start {
      val builder = WorkflowOptions.newBuilder()
        .setTaskQueue(DRIVER_TASK_QUEUE)
        .setWorkflowExecutionTimeout(Duration.ofHours(24))
      if (workflowId != null) {
        builder.setWorkflowId(workflowId)
          .setWorkflowIdReusePolicy(WorkflowIdReusePolicy.WORKFLOW_ID_REUSE_POLICY_REJECT_DUPLICATE)
      }
      client.newWorkflowStub(FederatedTaskWorkflow::class.java, builder.build()).execute(wfTask)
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
    val draft = FederatedTaskStatus(
      taskId = taskId, result = null, error = null, taskUrl = taskUrl, progress = progress, errors = errors,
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
      WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_CANCELED,
      WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_TERMINATED -> draft.copy(cancelled = true)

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
