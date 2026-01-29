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
import org.jetbrains.ifed.driver.api.http.*
import org.jetbrains.ifed.driver.api.temporal.Constants.Companion.DRIVER_TASK_QUEUE
import org.jetbrains.ifed.driver.api.temporal.FederatedTaskWorkflow
import org.jetbrains.ifed.driver.api.temporal.WorkflowStorage
import org.jetbrains.ifed.driver.api.temporal.WorkflowTask
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.io.PrintWriter
import java.io.StringWriter
import java.time.Duration
import java.util.*

class DriverCore(
  private val client: WorkflowClient,
  private val storageInner: ArtifactStorageSpec, // todo: leave only one storage
  private val storageOuter: ArtifactStorageSpec,
  private val temporalUiUrl: String? = null,
  private val accessTtl: Duration = Duration.ofMinutes(15)
) : DriverApi, AutoCloseable {
  companion object {
    private val log: Logger = LoggerFactory.getLogger(DriverCore::class.java)
  }

  private val storage: ArtifactStorage

  init {
    GcsStorageProvider.register()
    storage = createArtifactStorage(storageOuter)
  }

  override fun close() {
    storage.close()
  }

  override suspend fun createTask(task: FederatedTask): FederatedTaskStatus {
    val wfTask = WorkflowTask.of(task, WorkflowStorage(storageInner, storageOuter), accessTtl)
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
    return when (status) {
      WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_CONTINUED_AS_NEW,
      WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_RUNNING -> draft

      WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_FAILED,
      WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_CANCELED,
      WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_TERMINATED,
      WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_TIMED_OUT,
      WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_COMPLETED -> {
        val stub = client.newUntypedWorkflowStub(taskId)
        try {
          val result = FederatedTaskResult(
            targetState = storage.readAccess(stub.getResult(FederatedTaskResult::class.java).targetState, accessTtl),
            storage = storage.accessStorage
          )
          draft.copy(result = result)
        } catch (e: WorkflowFailedException) {
          val failureMessage = extractDetailedErrorMessage(e)
          log.error("Workflow failed: $failureMessage", e)
          draft.copy(error = failureMessage)
        } catch (e: Exception) {
          log.error("Failed to get result for task $taskId: ${e.message}", e)
          draft.copy(error = "Failed to get result for task $taskId: ${e.message}")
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
    return ArtifactUploadResponse(
      storage = storage.accessStorage,
      uploads = targets.associateWith {
        val path = "uploads/$uploadId/$it"
        val uploadUri = storage.writeAccess(path, accessTtl)
        UploadInfo(path = path, uploadUri = uploadUri)
      }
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
    val stackTrace = StringWriter().also { error.printStackTrace(PrintWriter(it)) }.toString()
    return stackTrace
  }

  private fun constructTaskUrl(workflowId: String, runId: String): String? {
    if (temporalUiUrl == null) {
      return null
    }
    val namespace = client.options.namespace
    return "$temporalUiUrl/namespaces/$namespace/workflows/$workflowId/$runId"
  }
}
