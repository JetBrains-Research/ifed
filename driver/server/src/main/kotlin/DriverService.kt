package org.jetbrains.ifed.driver.service

import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.temporal.api.common.v1.WorkflowExecution
import io.temporal.api.enums.v1.WorkflowExecutionStatus
import io.temporal.api.workflowservice.v1.DescribeWorkflowExecutionRequest
import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowFailedException
import io.temporal.client.WorkflowNotFoundException
import io.temporal.client.WorkflowOptions
import io.temporal.failure.ApplicationFailure
import io.temporal.failure.ChildWorkflowFailure
import io.temporal.worker.Worker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.common.server.notFound
import org.jetbrains.ifed.common.server.validateGt
import org.jetbrains.ifed.common.server.validateNe
import org.jetbrains.ifed.common.worker.WorkerService
import org.jetbrains.ifed.driver.api.http.FederatedTask
import org.jetbrains.ifed.driver.api.http.FederatedTaskResult
import org.jetbrains.ifed.driver.api.http.FederatedTaskStatus
import org.jetbrains.ifed.driver.api.temporal.Constants
import org.jetbrains.ifed.driver.api.temporal.FederatedTaskWorkflow
import org.jetbrains.ifed.driver.core.FederatedIterationWorkflowImpl
import org.jetbrains.ifed.driver.core.FederatedTaskWorkflowImpl
import org.slf4j.LoggerFactory
import java.io.PrintWriter
import java.io.StringWriter

class DriverService(ctx: DriverContext) : WorkerService(
  serviceName = "Driver",
  port = ctx.port,
  temporalEndpoint = ctx.temporalEndpoint,
  taskQueue = Constants.DRIVER_TASK_QUEUE,
  log = LoggerFactory.getLogger(DriverService::class.java)
) {
  override fun Application.httpRoutes() {
    routing {
      route("/driver/v1/tasks") {
        post {
          val spec = call.receive<FederatedTask>()
          validateTask(spec) ?: return@post
          val task = WorkflowClient.start {
            val options = WorkflowOptions.newBuilder().setTaskQueue(Constants.DRIVER_TASK_QUEUE).build()
            client.newWorkflowStub(FederatedTaskWorkflow::class.java, options).execute(spec)
          }

          call.respond(
            FederatedTaskStatus(
              taskId = task.workflowId,
              result = null,
              error = null
            )
          )
        }
        get("/{task-id}") {
          log.info("Handling GET /driver/v1/tasks/{task-id} request")
          val taskId = call.parameters["task-id"]
          validateNe("task-id", taskId, null) ?: return@get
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
            notFound("Federated task with id $taskId not found: $e")
            return@get
          }

          val status = description.workflowExecutionInfo.status
          log.info("Workflow status for task $taskId: $status")
          val draft = FederatedTaskStatus(taskId = taskId!!, result = null, error = null)
          val response = when (status) {
            WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_CONTINUED_AS_NEW,
            WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_RUNNING -> draft

            WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_FAILED,
            WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_CANCELED,
            WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_TERMINATED,
            WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_TIMED_OUT,
            WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_COMPLETED -> {
              val stub = client.newUntypedWorkflowStub(taskId)
              try {
                draft.copy(result = stub.getResult(FederatedTaskResult::class.java))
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

          call.respond(response)
        }
      }
    }
  }

  override fun temporalJobs(worker: Worker) {
    worker.registerWorkflowImplementationTypes(
      FederatedTaskWorkflowImpl::class.java,
      FederatedIterationWorkflowImpl::class.java,
    )
  }

  private suspend fun RoutingContext.validateTask(task: FederatedTask): Unit? {
    validateGt("iterationCount", task.iterationCount, 0) ?: return null
    task.population.apply {
      validateNe("population.name", name, "") ?: return null
      validateGt("population.cardinality.min", cardinality, 0) ?: return null
    }

    return Unit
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
}
