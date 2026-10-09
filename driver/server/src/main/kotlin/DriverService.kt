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
import org.jetbrains.ifed.common.server.validateThat
import org.jetbrains.ifed.common.worker.WorkerService
import org.jetbrains.ifed.driver.api.http.AbortRequest
import org.jetbrains.ifed.driver.api.http.DriverApi
import org.jetbrains.ifed.driver.api.http.FederatedIterationSpec
import org.jetbrains.ifed.driver.api.http.FederatedTask
import org.jetbrains.ifed.driver.api.http.FinishRequest
import org.jetbrains.ifed.driver.api.http.IDEMPOTENCY_KEY_HEADER
import org.jetbrains.ifed.engine.pytorch.common.PytorchRuntime
import org.jetbrains.ifed.driver.api.http.IterationConflictException
import org.jetbrains.ifed.driver.api.temporal.Constants
import org.jetbrains.ifed.driver.core.DriverCore
import org.jetbrains.ifed.executor.client.ExecutorClient
import org.jetbrains.ifed.driver.core.FederatedIterationWorkflowImpl
import org.jetbrains.ifed.driver.core.FederatedTaskWorkflowImpl
import org.jetbrains.ifed.population.VersionRange
import org.slf4j.LoggerFactory

private val log = LoggerFactory.getLogger("org.jetbrains.ifed.driver.service.DriverRoutes")

fun Routing.driverRoutes(driver: DriverApi, engineRuntime: EngineRuntimeSource) {
  route("/driver/v1") {
    route("/tasks") {
      post {
        val spec = call.receive<FederatedTask>()
        validateTask(spec, engineRuntime) ?: return@post
        val key = call.request.header(IDEMPOTENCY_KEY_HEADER)?.trim()?.takeIf { it.isNotEmpty() }
        val status = driver.createTask(spec, key)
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
      get("/{task-id}/attachment") {
        reportingNotFound("Federated task with id $taskId not found") {
          call.respond(driver.getTaskAttachment(taskId))
        }
      }
      post("/{task-id}:cancel") {
        val taskId = call.parameters["task-id"]
        validateNe("task-id", taskId, null) ?: return@post
        val req = call.receive<AbortRequest>()
        call.respond(driver.abortTask(taskId!!, req.force))
      }
      post("/{task-id}:finish") {
        val req = call.receive<FinishRequest>()
        validateGe("afterIteration", req.afterIteration, 1L) ?: return@post
        reportingNotFound("Federated task with id $taskId not found") {
          try {
            call.respond(driver.finishTask(taskId, req.afterIteration))
          } catch (e: IterationConflictException) {
            call.respond(HttpStatusCode.Conflict, e.message ?: "Session completion conflict")
          }
        }
      }
      route("/{task-id}/iterations") {
        post {
          val spec = call.receive<FederatedIterationSpec>()
          validateIteration(spec) ?: return@post
          reportingNotFound("Federated task with id $taskId not found") {
            try {
              val status = driver.createIteration(taskId, spec)
              call.response.header(HttpHeaders.Location, "/driver/v1/tasks/$taskId/iterations/${status.iterationNumber}")
              call.respond(status)
            } catch (e: IterationConflictException) {
              log.debug("iteration request conflict on task {}: {}", taskId, e.message)
              call.respond(HttpStatusCode.Conflict, e.message ?: "Iteration request conflict")
            }
          }
        }
        get {
          val from = call.request.queryParameters["from"]?.toLongOrNull() ?: 1L
          val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: ITERATION_PAGE_DEFAULT
          validateGe("from", from, 1L) ?: return@get
          validateGe("limit", limit, 1) ?: return@get
          validateLe("limit", limit, MAX_ITERATION_PAGE) ?: return@get
          reportingNotFound("Federated task with id $taskId not found") {
            call.respond(driver.listIterations(taskId, from, limit))
          }
        }
        get("/{iteration}") {
          val iteration = iterationNumber() ?: return@get
          reportingNotFound("Iteration $iteration of federated task $taskId not found") {
            call.respond(driver.getIteration(taskId, iteration))
          }
        }
        post("/{iteration}:cancel") {
          val iteration = iterationNumber() ?: return@post
          reportingNotFound("Iteration $iteration of federated task $taskId not found") {
            call.respond(driver.cancelIteration(taskId, iteration))
          }
        }
      }
    }
    // The same checks the real submission runs, offered before the client compiles and
    // uploads. Artifact references are not among them, so a caller may leave them empty.
    post("/tasks:validate") {
      val spec = call.receive<FederatedTask>()
      validateTask(spec, engineRuntime) ?: return@post
      call.respond(HttpStatusCode.NoContent)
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
private const val ITERATION_PAGE_DEFAULT = 100
private const val MAX_ITERATION_PAGE = 1000
private const val MAX_ITERATION_CARDINALITY = 10_000

// Ktor cannot match a nested route without the segment, so the parameter is always present.
private val RoutingContext.taskId: String
  get() = call.parameters["task-id"] ?: error("task-id route parameter is missing")

// Ktor matches any {iteration} segment, so a non-numeric one is rejected here.
private suspend fun RoutingContext.iterationNumber(): Long? {
  val iteration = call.parameters["iteration"]?.toLongOrNull()
  if (iteration == null) {
    validateNe("iteration", iteration, null)
    return null
  }
  validateGe("iteration", iteration, 1L) ?: return null
  return iteration
}

private suspend fun RoutingContext.reportingNotFound(message: String, body: suspend () -> Unit) {
  try {
    body()
  } catch (e: WorkflowNotFoundException) {
    log.debug("{}: {}", message, e.message)
    notFound(message)
  }
}

private suspend fun RoutingContext.validateTask(
  task: FederatedTask,
  engineRuntime: EngineRuntimeSource,
): Unit? {
  val required = task.computation.policy.require
  validateThat("policy.require.gpuDevice", "must be cuda or mps") {
    required.gpuDevice == null || required.gpuDevice in setOf("cuda", "mps")
  } ?: return null
  validateThat("policy.require.gpuDevice", "conflicts with CPU execution") {
    required.gpuDevice == null || required.gpu != false
  } ?: return null
  validateGe("iterationCount", task.iterationCount, 0) ?: return null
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
  // Engine-independent: every agent has a runtime version, so every task states which ones
  // it accepts. The tool fills it from its own agent build; a bare HTTP client must say.
  task.computation.policy.require.runtimeVersion.let { spec ->
    validateThat(
      "policy.require.runtime-version",
      "is required: the task must declare which agent runtime versions it accepts " +
        "(e.g. \"2.*\"); use \"*\" to accept any",
    ) { !spec.isNullOrBlank() } ?: return null
    validateVersionRange("policy.require.runtime-version", spec!!) ?: return null
  }
  validatePlanRuntime(task, engineRuntime) ?: return null
  return Unit
}

/**
 * The plan states what it was compiled against; the executor states what it runs. A bundle
 * carries interpreter-specific bytecode and torch-specific TorchScript, so a mismatch cannot
 * be recovered at load time — it is refused here, before the client compiles and uploads.
 *
 * Driven by whatever the executor reports for the engine, so an engine that declares nothing
 * is simply unchecked and gains a gate the moment it starts declaring.
 */
private suspend fun RoutingContext.validatePlanRuntime(
  task: FederatedTask,
  engineRuntime: EngineRuntimeSource,
): Unit? {
  val engine = task.computation.engine
  val server = try {
    engineRuntime.of(engine.type.name.lowercase())
  } catch (e: Exception) {
    log.error("Cannot read the executor runtime, refusing to validate the plan", e)
    call.respond(HttpStatusCode.ServiceUnavailable, "executor runtime is unavailable; retry later")
    return null
  }
  if (server.isEmpty()) return Unit
  // An engine whose plan format has an ABI has one on the agent side too, so the task must
  // say which agents can run it. Defaulting that server-side would let a stale client's
  // pin pass silently; an omission is a client bug and is reported as one.
  if (server.containsKey(PytorchRuntime.ABI)) {
    val required = task.computation.policy.require.engineVersion
    validateThat(
      "policy.require.engine-version",
      "is required for ${engine.type.name.lowercase()}: the task must declare which agent ABI " +
        "versions can run this plan (e.g. \"3.*\"); use \"*\" to accept any",
    ) { !required.isNullOrEmpty() } ?: return null
    for (spec in required!!) {
      validateVersionRange("policy.require.engine-version", spec) ?: return null
    }
  }
  for ((fact, expected) in server) {
    val declared = engine.runtime[fact]
    val field = "computation.engine.runtime.$fact"
    validateThat(field, "is missing: upgrade the ifed client, which predates this contract") {
      declared != null
    } ?: return null
    // The ABI promises compatibility across a major, so a patch or minor release of it must
    // not invalidate a plan already compiled. Everything else is version-locked exactly.
    val matches =
      if (fact == PytorchRuntime.ABI) declared!!.substringBefore('.') == expected.substringBefore('.')
      else declared == expected
    validateThat(field, "is $declared, this server runs $expected") { matches } ?: return null
  }
  return Unit
}

private suspend fun RoutingContext.validateIteration(spec: FederatedIterationSpec): Unit? {
  validateGe("afterIteration", spec.afterIteration, 0L) ?: return null
  validateNe("sourceState.path", spec.sourceState.path, "") ?: return null
  validateThat("sourceState.path", "must be a relative path without '..'") {
    !spec.sourceState.path.contains("..") && !spec.sourceState.path.startsWith("/")
  } ?: return null
  // An empty checksum makes agents skip verification.
  validateNe("sourceState.checksum", spec.sourceState.checksum, "") ?: return null
  spec.cardinality?.let {
    validateGe("cardinality", it, 1) ?: return null
    validateLe("cardinality (max $MAX_ITERATION_CARDINALITY)", it, MAX_ITERATION_CARDINALITY) ?: return null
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
  private val engineRuntime = ExecutorRuntimeSource(ExecutorClient(ctx.executorEndpoint))

  override fun Application.httpRoutes() {
    routing { driverRoutes(core, engineRuntime) }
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
