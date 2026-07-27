package org.jetbrains.ifed.driver.core

import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.temporal.api.common.v1.WorkflowExecution
import io.temporal.api.enums.v1.WorkflowExecutionStatus
import io.temporal.api.workflowservice.v1.DescribeWorkflowExecutionRequest
import io.temporal.api.workflowservice.v1.DescribeWorkflowExecutionResponse
import io.temporal.client.WorkflowClient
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
  private val workDir: String,
) : ScopedDriver, AutoCloseable {
  companion object {
    private val log: Logger = LoggerFactory.getLogger(DriverCore::class.java)
    private const val TASK_WORKFLOW_TYPE = "FederatedTaskWorkflow"
    private const val OWNER_MEMO_KEY = "owner"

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

  // Enforced here so every entry point (HTTP, simulation) is held to the same rules.
  override suspend fun createTask(task: FederatedTask, principal: String): FederatedTaskStatus {
    validateFederatedTask(task, principal)?.let { throw InvalidTaskSpecException(it) }
    return startTask(task.withOwnedSeparationGroup(principal), principal)
  }

  // The client-visible id IS the Temporal-generated workflow id, so every derived namespace is collision-free.
  private suspend fun startTask(task: FederatedTask, principal: String): FederatedTaskStatus {
    val wfTask = WorkflowTask.of(task, storageSpec, accessTtl, workDir)
    val execution = WorkflowClient.start {
      val options = WorkflowOptions.newBuilder()
        .setTaskQueue(DRIVER_TASK_QUEUE)
        .setWorkflowExecutionTimeout(Duration.ofHours(24))
        .setMemo(mapOf(OWNER_MEMO_KEY to principal))
        .build()
      client.newWorkflowStub(FederatedTaskWorkflow::class.java, options).execute(wfTask)
    }
    val taskId = execution.workflowId
    return FederatedTaskStatus(
      taskId = taskId,
      result = null,
      error = null,
      taskUrl = constructTaskUrl(taskId, execution.runId),
      metricsUrl = metricsDashboardUrl(metricsUiUrl, task.metrics?.backend, task.metrics?.project, taskId),
    )
  }

  // Owner-namespaced so a tenant cannot join (or stall) another tenant's separation group.
  private fun FederatedTask.withOwnedSeparationGroup(principal: String): FederatedTask {
    val separation = computation.policy.assignSeparation
    val clientKey = separation.separationGroupKey?.takeUnless(String::isBlank) ?: return this
    return copy(
      computation = computation.copy(
        policy = computation.policy.copy(
          assignSeparation = separation.copy(
            separationGroupKey = separationGroupKeyOf(principal, clientKey)
          )
        )
      )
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
    } catch (e: StatusRuntimeException) {
      if (!isNotFound(e)) throw e
      // Raw gRPC surfaces a missing workflow as NOT_FOUND; normalize to the SDK type callers catch.
      log.debug("Federated task with id {} not found: {}", taskId, e.message)
      throw notFound(taskId, "gRPC ${e.status.code}: ${e.message}")
    }
  }

  // The only thing separating tenants: a mismatched owner is reported as absent (uniform 404, never 403).
  private fun assertOwner(taskId: String, description: DescribeWorkflowExecutionResponse, principal: String) {
    val payload = description.workflowExecutionInfo.memo.fieldsMap[OWNER_MEMO_KEY]
    val owner = payload?.let { client.options.dataConverter.fromPayload(it, String::class.java, String::class.java) }
    if (owner != principal) {
      log.warn("Owner mismatch for task {}: reporting as not found", taskId)
      throw notFound(taskId, "owner mismatch")
    }
  }

  private fun notFound(taskId: String, reason: String): WorkflowNotFoundException = WorkflowNotFoundException(
    WorkflowExecution.newBuilder().setWorkflowId(taskId).build(), TASK_WORKFLOW_TYPE, RuntimeException(reason),
  )

  override suspend fun getTaskStatus(taskId: String, principal: String): FederatedTaskStatus {
    validateTaskId(taskId) // input hygiene on ids arriving from clients; tenancy is the owner memo
    return statusOf(taskId, principal)
  }

  private suspend fun statusOf(taskId: String, principal: String): FederatedTaskStatus =
    statusFromDescription(describe(taskId), taskId, principal)

  private suspend fun statusFromDescription(
    description: DescribeWorkflowExecutionResponse,
    taskId: String,
    principal: String,
  ): FederatedTaskStatus {
    assertOwner(taskId, description, principal)
    val status = description.workflowExecutionInfo.status
    log.debug("Workflow status for task {}: {}", taskId, status)
    val runId = description.workflowExecutionInfo.execution.runId
    val taskUrl = constructTaskUrl(taskId, runId)
    // One lightweight client-side stub reused for both queries.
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

  // Absent, foreign-owned or wrong-type ids surface as 404; "already gone" needs an observed terminal state.
  override suspend fun abortTask(taskId: String, force: Boolean, principal: String): FederatedTaskStatus {
    validateTaskId(taskId)
    val description = describe(taskId)
    assertOwner(taskId, description, principal)
    if (description.workflowExecutionInfo.type.name != TASK_WORKFLOW_TYPE) {
      log.warn("Abort refused for non-task workflow {}: reporting as not found", taskId)
      throw notFound(taskId, "not a federated task")
    }
    if (isTerminal(description.workflowExecutionInfo.status)) {
      log.debug("Task {} already terminal on abort (force={}); returning current status", taskId, force)
      return statusFromDescription(description, taskId, principal)
    }
    withContext(Dispatchers.IO) {
      val stub = client.newUntypedWorkflowStub(taskId)
      try {
        if (force) stub.terminate("aborted by user") else stub.cancel()
      } catch (e: Throwable) {
        if (!isNotFound(e)) throw e
        log.debug("Task {} already closed on abort (force={}): {}", taskId, force, e.message)
      }
    }
    return statusOf(taskId, principal)
  }

  private fun isTerminal(status: WorkflowExecutionStatus): Boolean = when (status) {
    WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_COMPLETED,
    WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_FAILED,
    WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_CANCELED,
    WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_TERMINATED,
    WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_TIMED_OUT -> true
    else -> false
  }

  override suspend fun getUploads(targets: List<String>, principal: String): ArtifactUploadResponse {
    val uploadId = UUID.randomUUID().toString()
    val prefix = "${uploadPrefix(principal)}$uploadId/"
    return ArtifactUploadResponse(
      storage = storage.accessStorage,
      uploads = targets.associateWith {
        validateUploadTarget(it)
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
