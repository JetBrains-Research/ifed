package org.jetbrains.ifed.driver.service

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.temporal.client.WorkflowNotFoundException
import io.temporal.worker.Worker
import org.jetbrains.ifed.common.server.notFound
import org.jetbrains.ifed.common.server.validateGe
import org.jetbrains.ifed.common.server.validateGt
import org.jetbrains.ifed.common.server.validateLe
import org.jetbrains.ifed.common.server.validateNe
import org.jetbrains.ifed.common.worker.WorkerService
import org.jetbrains.ifed.driver.api.http.AbortRequest
import org.jetbrains.ifed.driver.api.http.DriverApi
import org.jetbrains.ifed.driver.api.http.FederatedTask
import org.jetbrains.ifed.driver.api.http.RoundInputRequest
import org.jetbrains.ifed.driver.api.http.RoundRejectedException
import org.jetbrains.ifed.driver.api.http.RoundRejection
import org.jetbrains.ifed.driver.api.http.RoundResultExpiredException
import org.jetbrains.ifed.driver.api.temporal.Constants
import org.jetbrains.ifed.driver.core.DriverCore
import org.jetbrains.ifed.driver.core.FederatedIterationWorkflowImpl
import org.jetbrains.ifed.driver.core.FederatedTaskWorkflowImpl
import org.jetbrains.ifed.driver.core.RoundCatalogActivityImpl
import org.jetbrains.ifed.population.VersionRange
import org.slf4j.LoggerFactory

private val log = LoggerFactory.getLogger("org.jetbrains.ifed.driver.service.DriverRoutes")

fun Routing.driverRoutes(driver: DriverApi) {
  route("/driver/v1") {
    route("/tasks") {
      post {
        val spec = call.receive<FederatedTask>()
        validateTask(spec) ?: return@post
        val status = driver.createTask(spec)
        call.respond(status)
      }
      get("/{task-id}") {
        val taskId = call.parameters["task-id"]
        validateNe("task-id", taskId, null) ?: return@get
        try {
          val status = driver.getTaskStatus(taskId!!)
          call.respond(status)
        } catch (e: WorkflowNotFoundException) {
          log.debug("task {} not found: {}", taskId, e.message)
          notFound("Federated task with id $taskId not found")
        }
      }
      post("/{task-id}:cancel") {
        val taskId = call.parameters["task-id"]
        validateNe("task-id", taskId, null) ?: return@post
        val req = call.receive<AbortRequest>()
        call.respond(driver.abortTask(taskId!!, req.force))
      }
      post("/{task-id}:complete") {
        val taskId = call.parameters["task-id"]
        validateNe("task-id", taskId, null) ?: return@post
        try {
          call.respond(driver.completeTask(taskId!!))
        } catch (e: WorkflowNotFoundException) {
          log.debug("task {} not found on complete: {}", taskId, e.message)
          notFound("Federated task with id $taskId not found")
        }
      }
      post("/{task-id}/rounds") {
        val taskId = call.parameters["task-id"]
        validateNe("task-id", taskId, null) ?: return@post
        val input = call.receive<RoundInputRequest>()
        validateGt("iteration", input.iteration, 0) ?: return@post
        if (!input.useInit) {
          validateNe("path", input.path, "") ?: return@post
        }
        try {
          driver.submitRound(taskId!!, input)
          call.respond(HttpStatusCode.Accepted)
        } catch (e: RoundRejectedException) {
          call.respond(statusForRejection(e.code), RoundRejection(e.code, e.message ?: e.code))
        } catch (e: WorkflowNotFoundException) {
          log.debug("task {} not found on round submit: {}", taskId, e.message)
          notFound("Federated task with id $taskId not found")
        }
      }
      get("/{task-id}/rounds/{iteration}") {
        val taskId = call.parameters["task-id"]
        validateNe("task-id", taskId, null) ?: return@get
        val iteration = call.parameters["iteration"]?.toLongOrNull()
        if (iteration == null || iteration < 1) {
          call.respondText(text = "iteration must be a positive number", status = HttpStatusCode.BadRequest)
          return@get
        }
        try {
          call.respond(driver.getRound(taskId!!, iteration))
        } catch (e: RoundResultExpiredException) {
          call.respond(HttpStatusCode.Gone, RoundRejection("ROUND_RESULT_EXPIRED", e.message ?: "expired"))
        } catch (e: WorkflowNotFoundException) {
          log.debug("task {} not found on round query: {}", taskId, e.message)
          notFound("Federated task with id $taskId not found")
        }
      }
    }
    get("/uploads") {
      val targets = call.parameters.getAll("target")
      if (targets == null) {
        call.respondText(text = "Target must be specified", status = HttpStatusCode.BadRequest)
      } else {
        val uploads = driver.getUploads(targets)
        call.respond(uploads)
      }
    }
  }
}

private const val MAX_SLICE = 10_000_000
private val TASK_ID_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")

private fun statusForRejection(code: String): HttpStatusCode = when (code) {
  "USE_INIT_ONLY_ROUND_1", "EXCEEDS_ITERATION_COUNT" -> HttpStatusCode.UnprocessableEntity // 422
  "MISSING_PATH" -> HttpStatusCode.BadRequest // 400
  // ROUND_IN_PROGRESS / ALREADY_FINALIZED / OUT_OF_ORDER / TASK_COMPLETED / TASK_CANCELLED / NOT_INTERACTIVE
  else -> HttpStatusCode.Conflict // 409
}

private suspend fun RoutingContext.validateTask(task: FederatedTask): Unit? {
  task.taskId?.let {
    if (!TASK_ID_REGEX.matches(it)) {
      call.respondText("Invalid taskId (allowed: ^[A-Za-z0-9][A-Za-z0-9._-]{0,63}\$)", status = HttpStatusCode.BadRequest)
      return null
    }
  }
  val iterationCount = task.iterationCount
  if (iterationCount == null) {
    if (!task.interactive) {
      call.respondText("iterationCount is required for non-interactive tasks", status = HttpStatusCode.BadRequest)
      return null
    }
  } else {
    validateGt("iterationCount", iterationCount, 0) ?: return null
  }
  if (task.interactive) {
    validateGt("roundInputTimeoutSeconds", task.roundInputTimeoutSeconds, 0) ?: return null
  }
  task.idleDeadlineSeconds?.let { validateGt("idleDeadlineSeconds", it, 0) ?: return null }
  task.roundRetentionDays?.let { validateGt("roundRetentionDays", it, 0) ?: return null }
  task.population.apply {
    validateNe("population.name", name, "") ?: return null
    validateGt("population.cardinality.min", cardinality, 0) ?: return null
  }
  for (policy in task.computation.policy.dataAvailability) {
    validateGe("policy.dataAvailability[${policy.dataset}].minCount", policy.minCount, 0) ?: return null
    val slice = policy.slice ?: continue
    val field = "policy.dataAvailability[${policy.dataset}].slice"
    validateGt(field, slice, 0) ?: return null
    validateGe("$field (vs minCount=${policy.minCount})", slice, policy.minCount) ?: return null
    validateLe("$field (max $MAX_SLICE)", slice, MAX_SLICE) ?: return null
  }
  task.computation.policy.require.runtimeVersion?.let {
    validateVersionRange("policy.require.runtime-version", it) ?: return null
  }
  return Unit
}

private suspend fun RoutingContext.validateVersionRange(field: String, spec: String): Unit? {
  return try {
    VersionRange.of(spec)
    Unit
  } catch (e: IllegalArgumentException) {
    call.respond(HttpStatusCode.BadRequest, "$field: ${e.message}")
    null
  }
}

class DriverService(ctx: DriverContext) : WorkerService(
  serviceName = "Driver",
  port = ctx.port,
  temporalEndpoint = ctx.temporalEndpoint,
  taskQueue = Constants.DRIVER_TASK_QUEUE,
  tls = ctx.tls,
  log = LoggerFactory.getLogger(DriverService::class.java)
) {
  private val core = DriverCore(client, ctx.storage, ctx.temporalUiUrl, ctx.accessTtl)
  private val roundCatalog = RoundCatalogActivityImpl()

  override fun Application.httpRoutes() {
    routing { driverRoutes(core) }
  }

  override fun temporalJobs(worker: Worker) {
    worker.registerWorkflowImplementationTypes(
      FederatedTaskWorkflowImpl::class.java,
      FederatedIterationWorkflowImpl::class.java,
    )
    worker.registerActivitiesImplementations(roundCatalog)
  }

  override fun close() {
    roundCatalog.close()
    core.close()
    super.close()
  }
}
