package org.jetbrains.ifed.driver.service

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.temporal.client.WorkflowNotFoundException
import io.temporal.worker.Worker
import org.jetbrains.ifed.common.server.notFound
import org.jetbrains.ifed.common.server.validateGt
import org.jetbrains.ifed.common.server.validateNe
import org.jetbrains.ifed.common.worker.WorkerService
import org.jetbrains.ifed.driver.api.http.FederatedTask
import org.jetbrains.ifed.driver.api.http.OAuthConfig
import org.jetbrains.ifed.driver.api.temporal.Constants
import org.jetbrains.ifed.driver.core.DriverCore
import org.jetbrains.ifed.driver.core.FederatedIterationWorkflowImpl
import org.jetbrains.ifed.driver.core.FederatedTaskWorkflowImpl
import org.slf4j.LoggerFactory

class DriverService(private val ctx: DriverContext) : WorkerService(
  serviceName = "Driver",
  port = ctx.port,
  temporalEndpoint = ctx.temporalEndpoint,
  taskQueue = Constants.DRIVER_TASK_QUEUE,
  tls = ctx.tls,
  log = LoggerFactory.getLogger(DriverService::class.java)
) {
  private val core =
    DriverCore(client, ctx.storage, ctx.temporalUiUrl, ctx.accessTtl)

  override fun Application.httpRoutes() {
    routing {
      route("/driver/v1") {
        route("/tasks") {
          post {
            val spec = call.receive<FederatedTask>()
            validateTask(spec) ?: return@post
            val status = core.createTask(spec)
            call.respond(status)
          }
          get("/{task-id}") {
            log.info("Handling GET /driver/v1/tasks/{task-id} request")
            val taskId = call.parameters["task-id"]
            validateNe("task-id", taskId, null) ?: return@get
            try {
              val status = core.getTaskStatus(taskId!!)
              call.respond(status)
            } catch (e: WorkflowNotFoundException) {
              log.warn("Federated task with id $taskId not found: $e")
              notFound("Federated task with id $taskId not found: $e")
            }
          }
        }
        get("/uploads") {
          val targets = call.parameters.getAll("target")
          if (targets == null) {
            call.respondText(text = "Target must be specified", status = HttpStatusCode.BadRequest)
          } else {
            val uploads = core.getUploads(targets)
            call.respond(uploads)
          }
        }
        get("/oauth/config") {
          call.respond(OAuthConfig(clientId = ctx.oauthClientId))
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

  override fun close() {
    core.close()
    super.close()
  }
}
