package org.jetbrains.ifed.executor.service

import io.ktor.server.application.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.temporal.worker.Worker
import io.temporal.worker.WorkerOptions
import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.common.worker.WorkerService
import org.jetbrains.ifed.engine.api.server.ServerEngineFactory
import org.jetbrains.ifed.engine.factory.sandbox.server.SandboxServerEngineFactory
import org.jetbrains.ifed.executor.api.Constants
import org.jetbrains.ifed.executor.core.ExecutionActivityImpl
import org.jetbrains.ifed.executor.core.ExecutorCore
import org.slf4j.LoggerFactory
import java.time.Duration

fun Routing.executorCatalogRoutes(core: ExecutorCore) {
  route("/executor/v1") {
    get("/catalog") {
      call.respond(core.catalog())
    }
  }
}

class ExecutorService(private val ctx: ExecutorContext) : WorkerService(
  serviceName = "Executor",
  port = ctx.port,
  temporalEndpoint = ctx.temporalEndpoint,
  taskQueue = Constants.EXECUTION_TASK_QUEUE,
  tls = ctx.tls,
  log = LoggerFactory.getLogger(ExecutorService::class.java),
) {

  override val workerShutdownTimeoutSeconds: Long = 120

  private var engines: ServerEngineFactory? = null
  private var activity: ExecutionActivityImpl? = null
  private val core = ExecutorCore(ctx.sandbox.envFactory)

  override fun Application.httpRoutes() {
    routing {
      executorCatalogRoutes(core)
    }
  }

  override fun temporalJobs(worker: Worker) {
    val factory = SandboxServerEngineFactory(ctx.sandbox)

    engines = factory
    runBlocking { factory.start() }
    val impl = ExecutionActivityImpl(engines = factory, tmpDir = ctx.tmpDir)
    activity = impl
    worker.registerActivitiesImplementations(impl)
  }

  override fun workerOptions(): WorkerOptions = WorkerOptions.newBuilder()
    .setMaxHeartbeatThrottleInterval(Duration.ofSeconds(5))
    .build()

  override fun close() {
    super.close()
    try {
      engines?.close()
    } finally {
      activity?.close()
    }
  }
}
