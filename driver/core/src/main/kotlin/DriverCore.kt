package org.jetbrains.ifed.driver.core

import io.temporal.api.common.v1.WorkflowExecution
import io.temporal.api.enums.v1.WorkflowExecutionStatus
import io.temporal.api.workflowservice.v1.DescribeWorkflowExecutionRequest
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
    val wfTask = WorkflowTask.of(task, storageSpec, accessTtl)
    val execution = WorkflowClient.start {
      val options = WorkflowOptions.newBuilder()
        .setTaskQueue(DRIVER_TASK_QUEUE)
        .setWorkflowExecutionTimeout(Duration.ofHours(24))
        .build()
      client.newWorkflowStub(FederatedTaskWorkflow::class.java, options).execute(wfTask)
    }
    val taskUrl = constructTaskUrl(execution.workflowId, execution.runId)
    return FederatedTaskStatus(
      taskId = execution.workflowId,
      result = null,
      error = null,
      taskUrl = taskUrl
    )
  }

  override suspend fun getTaskStatus(taskId: String): FederatedTaskStatus {
    val task = WorkflowExecution.newBuilder().setWorkflowId(taskId).build()
    val request = DescribeWorkflowExecutionRequest.newBuilder()
      .setNamespace(client.options.namespace)
      .setExecution(task)
      .build()
    val service = client.workflowServiceStubs.blockingStub()
    val description = try {
      withContext(Dispatchers.IO) { service.describeWorkflowExecution(request) }
    } catch (e: WorkflowNotFoundException) {
      log.warn("Federated task with id $taskId not found: $e")
      throw e
    }
    val status = description.workflowExecutionInfo.status
    log.debug("Workflow status for task {}: {}", taskId, status)
    val runId = description.workflowExecutionInfo.execution.runId
    val taskUrl = constructTaskUrl(taskId, runId)
    val draft = FederatedTaskStatus(taskId = taskId, result = null, error = null, taskUrl = taskUrl)
    // One stub reused for both progress and error-stats queries (two separate Temporal
    // RPCs underneath, but the stub itself is a lightweight client-side handle).
    val workflowStub = client.newWorkflowStub(FederatedTaskWorkflow::class.java, taskId)
    return when (status) {
      WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_CONTINUED_AS_NEW,
      WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_RUNNING -> {
        val progress = queryProgress(workflowStub, taskId)
        val errors = queryErrorStats(workflowStub, taskId)
        val metrics = queryMetrics(workflowStub, taskId)
        draft.copy(progress = progress, errors = errors, metrics = metrics)
      }

      WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_FAILED,
      WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_CANCELED,
      WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_TERMINATED,
      WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_TIMED_OUT,
      WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_COMPLETED -> {
        val progress = queryProgress(workflowStub, taskId)
        val errors = queryErrorStats(workflowStub, taskId)
        val metrics = queryMetrics(workflowStub, taskId)
        val stub = client.newUntypedWorkflowStub(taskId)
        try {
          val result = FederatedTaskResult(
            targetState = storage.readAccess(stub.getResult(FederatedTaskResult::class.java).targetState, accessTtl),
            storage = storage.accessStorage
          )
          draft.copy(result = result, progress = progress, errors = errors, metrics = metrics)
        } catch (e: WorkflowFailedException) {
          val failureMessage = extractDetailedErrorMessage(e)
          log.error("Workflow failed: $failureMessage", e)
          draft.copy(error = failureMessage, progress = progress, errors = errors, metrics = metrics)
        } catch (e: Exception) {
          log.error("Failed to get result for task $taskId: ${e.message}", e)
          draft.copy(error = "Failed to get result for task $taskId: ${e.message}", progress = progress, errors = errors, metrics = metrics)
        }
      }

      WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_UNSPECIFIED,
      WorkflowExecutionStatus.UNRECOGNIZED -> {
        log.error("Unknown workflow status: $status")
        draft.copy(error = "Unknown workflow status: $status")
      }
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

  private fun queryMetrics(stub: FederatedTaskWorkflow, taskId: String): TaskMetrics {
    return try {
      stub.getMetrics()
    } catch (e: Exception) {
      log.debug("Failed to query metrics for task {}: {}", taskId, e.message)
      TaskMetrics(emptyList())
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
