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
import org.jetbrains.ifed.common.server.validateMatches
import org.jetbrains.ifed.common.server.validateNe
import org.jetbrains.ifed.common.worker.WorkerService
import org.jetbrains.ifed.driver.api.http.AbortRequest
import org.jetbrains.ifed.driver.api.http.DriverApi
import org.jetbrains.ifed.driver.api.http.FederatedTask
import org.jetbrains.ifed.driver.api.temporal.Constants
import org.jetbrains.ifed.driver.core.DriverCore
import org.jetbrains.ifed.driver.core.FederatedIterationWorkflowImpl
import org.jetbrains.ifed.driver.core.FederatedTaskWorkflowImpl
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

// Int.MAX_VALUE headroom — beyond any real iteration count, keeps the agent's index math clear of Long overflow
private const val MAX_SEPARATION_INDEX = 2_147_483_647L
private const val MAX_GROUP_KEY_LEN = 128

// taskId becomes the Temporal workflow id + goes into task URLs, so constrain it before it reaches Temporal.
private const val MAX_TASK_ID_LEN = 256
private val TASK_ID_PATTERN = Regex("^[A-Za-z0-9._-]+$")

private suspend fun RoutingContext.validateTask(task: FederatedTask): Unit? {
  task.taskId?.let {
    validateLe("taskId.length", it.length, MAX_TASK_ID_LEN) ?: return null
    validateMatches("taskId", it, TASK_ID_PATTERN) ?: return null // rejects blank/empty/bad-charset
    // "." / ".." are path-reserved: downstream they compose into work-dir paths and would traverse
    validateNe("taskId", it, ".") ?: return null
    validateNe("taskId", it, "..") ?: return null
  }
  validateGt("iterationCount", task.iterationCount, 0) ?: return null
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
  task.computation.policy.assignSeparation.apply {
    validateGe("policy.assignSeparation.iterationDelta", iterationDelta, 0) ?: return null
    validateLe("policy.assignSeparation.iterationDelta", iterationDelta, MAX_SEPARATION_INDEX) ?: return null
    validateGe("policy.assignSeparation.separationBaseIndex", separationBaseIndex, 0) ?: return null
    validateLe("policy.assignSeparation.separationBaseIndex", separationBaseIndex, MAX_SEPARATION_INDEX) ?: return null
    separationGroupKey?.let {
      validateLe("policy.assignSeparation.separationGroupKey.length", it.length, MAX_GROUP_KEY_LEN) ?: return null
    }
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
  private val core = DriverCore(client, ctx.storage, ctx.temporalUiUrl, ctx.metricsUiUrl, ctx.accessTtl)

  override fun Application.httpRoutes() {
    routing { driverRoutes(core) }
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
