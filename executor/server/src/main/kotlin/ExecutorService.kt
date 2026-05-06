package org.jetbrains.ifed.executor.service

import io.ktor.server.application.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.temporal.worker.Worker
import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.common.serialize.jsonMapper
import org.jetbrains.ifed.common.worker.WorkerService
import org.jetbrains.ifed.engine.api.server.ServerEngineFactory
import org.jetbrains.ifed.engine.factory.sandbox.server.SandboxServerEngineFactory
import org.jetbrains.ifed.executor.api.Catalog
import org.jetbrains.ifed.executor.api.Constants
import org.jetbrains.ifed.executor.core.ExecutionActivityImpl
import org.slf4j.LoggerFactory

/**
 * Catalog of allowed packages + versions, loaded once from
 * executor/server/src/main/resources/catalog.json. Tool clients fetch this at
 * `ifed task init` time to populate the shared PyTorch venv via wheel cache.
 */
fun loadCatalog(): Catalog =
  (Catalog::class.java.getResourceAsStream("/catalog.json")
    ?: error("catalog.json not found on classpath"))
    .use { jsonMapper().readValue(it, Catalog::class.java) }

/**
 * Mounts `GET /executor/v1/catalog` returning the embedded `catalog.json`.
 * Reusable so other servers (e.g. the in-tool [Simulator]) can expose the
 * same endpoint without spinning up the full executor service.
 */
fun Routing.executorCatalogRoutes(catalog: Catalog = loadCatalog()) {
  route("/executor/v1") {
    get("/catalog") {
      call.respond(catalog)
    }
  }
}

class ExecutorService(private val ctx: ExecutorContext) : WorkerService(
  serviceName = "Executor",
  port = ctx.port,
  temporalEndpoint = ctx.temporalEndpoint,
  taskQueue = Constants.EXECUTION_TASK_QUEUE,
  tls = ctx.tls,
  log = LoggerFactory.getLogger(ExecutorService::class.java)
) {

  private var engines: ServerEngineFactory? = null
  private var activity: ExecutionActivityImpl? = null

  private val catalog: Catalog = loadCatalog()

  override fun Application.httpRoutes() {
    routing {
      executorCatalogRoutes(catalog)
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

  override fun close() {
    activity?.close()
    engines?.close()
    super.close()
  }
}
