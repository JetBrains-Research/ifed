package org.jetbrains.ifed.driver.service

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.temporal.client.WorkflowNotFoundException
import io.temporal.worker.Worker
import org.jetbrains.ifed.common.server.notFound
import org.jetbrains.ifed.common.server.validateNe
import org.jetbrains.ifed.common.worker.WorkerService
import org.jetbrains.ifed.driver.api.http.AbortRequest
import org.jetbrains.ifed.driver.api.http.DEFAULT_PRINCIPAL
import org.jetbrains.ifed.driver.api.http.FederatedTask
import org.jetbrains.ifed.driver.api.http.InvalidTaskIdException
import org.jetbrains.ifed.driver.api.http.InvalidTaskSpecException
import org.jetbrains.ifed.driver.api.http.InvalidUploadTargetException
import org.jetbrains.ifed.driver.api.http.ScopedDriver
import org.jetbrains.ifed.driver.api.http.validateFederatedTask
import org.jetbrains.ifed.driver.api.http.validateTaskId
import org.jetbrains.ifed.driver.api.temporal.Constants
import org.jetbrains.ifed.driver.core.DriverCore
import org.jetbrains.ifed.driver.core.FederatedIterationWorkflowImpl
import org.jetbrains.ifed.driver.core.FederatedTaskWorkflowImpl
import org.slf4j.LoggerFactory

private val log = LoggerFactory.getLogger("org.jetbrains.ifed.driver.service.DriverRoutes")

// Gateway-injected identity header; the gateway overwrites it on every authenticated request.
private const val PRINCIPAL_HEADER = "X-Auth-Request-Email"

// Resolves the caller principal from the gateway-injected email; fail-closed (401) when required and none is present.
private suspend fun RoutingContext.resolvePrincipal(requirePrincipal: Boolean): String? {
  val principal = call.request.headers[PRINCIPAL_HEADER]?.trim()?.takeUnless { it.isBlank() }
  // DEFAULT_PRINCIPAL is the unauthenticated sentinel, so a caller must never be able to claim it.
  if (principal == DEFAULT_PRINCIPAL) {
    call.respond(HttpStatusCode.Unauthorized, "Invalid authenticated principal")
    return null
  }
  if (requirePrincipal && principal == null) {
    call.respond(HttpStatusCode.Unauthorized, "Missing authenticated principal")
    return null
  }
  return principal ?: DEFAULT_PRINCIPAL
}

// Every task-scoped route resolves a principal FIRST; DriverRouteAuthorizationTest enumerates the routes to keep it so.
fun Routing.driverRoutes(driver: ScopedDriver, requirePrincipal: Boolean) {
  route("/driver/v1") {
    route("/tasks") {
      post {
        val principal = resolvePrincipal(requirePrincipal) ?: return@post
        val spec = call.receive<FederatedTask>()
        // Pre-check for a fast 400; DriverCore re-runs the same rules as the actual enforcement point.
        validateFederatedTask(spec, principal)?.let { return@post badRequest(it) }
        try {
          call.respond(driver.createTask(spec, principal))
        } catch (e: InvalidTaskSpecException) {
          badRequest(e.message ?: "invalid task spec")
        }
      }
      get("/{task-id}") {
        val principal = resolvePrincipal(requirePrincipal) ?: return@get
        val taskId = call.parameters["task-id"]
        validateNe("task-id", taskId, null) ?: return@get
        try {
          validateTaskId(taskId!!) // reject malformed/oversized before it reaches Temporal
        } catch (e: InvalidTaskIdException) {
          return@get badRequest(e.message ?: "invalid taskId")
        }
        try {
          val status = driver.getTaskStatus(taskId!!, principal)
          call.respond(status)
        } catch (e: WorkflowNotFoundException) {
          log.debug("task {} not found: {}", taskId, e.message)
          notFound("Federated task with id $taskId not found")
        }
      }
      post("/{task-id}:cancel") {
        val principal = resolvePrincipal(requirePrincipal) ?: return@post
        val taskId = call.parameters["task-id"]
        validateNe("task-id", taskId, null) ?: return@post
        try {
          validateTaskId(taskId!!) // reject malformed/oversized before it reaches Temporal
        } catch (e: InvalidTaskIdException) {
          return@post badRequest(e.message ?: "invalid taskId")
        }
        val req = call.receive<AbortRequest>()
        try {
          call.respond(driver.abortTask(taskId!!, req.force, principal))
        } catch (e: WorkflowNotFoundException) {
          log.debug("task {} not found on abort: {}", taskId, e.message)
          notFound("Federated task with id $taskId not found")
        }
      }
    }
    get("/uploads") {
      val principal = resolvePrincipal(requirePrincipal) ?: return@get
      val targets = call.parameters.getAll("target")
      if (targets == null) {
        badRequest("Target must be specified")
      } else {
        try {
          call.respond(driver.getUploads(targets, principal))
        } catch (e: InvalidUploadTargetException) {
          badRequest(e.message ?: "invalid upload target")
        }
      }
    }
  }
}

private suspend fun RoutingContext.badRequest(message: String) {
  log.warn(message)
  call.respondText(text = message, status = HttpStatusCode.BadRequest)
}

class DriverService(ctx: DriverContext) : WorkerService(
  serviceName = "Driver",
  port = ctx.port,
  temporalEndpoint = ctx.temporalEndpoint,
  taskQueue = Constants.DRIVER_TASK_QUEUE,
  tls = ctx.tls,
  log = LoggerFactory.getLogger(DriverService::class.java)
) {
  private val core = DriverCore(
    client, ctx.storage, ctx.temporalUiUrl, ctx.metricsUiUrl, ctx.accessTtl, ctx.workDir,
  )
  private val requirePrincipal = ctx.requirePrincipal

  override fun Application.httpRoutes() {
    routing { driverRoutes(core, requirePrincipal) }
  }

  override fun temporalJobs(worker: Worker) {
    worker.registerWorkflowImplementationTypes(
      FederatedTaskWorkflowImpl::class.java,
      FederatedIterationWorkflowImpl::class.java,
    )
  }

  override fun close() {
    core.close()
    super.close()
  }
}
