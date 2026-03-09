package org.jetbrains.ifed.executor.service

import io.ktor.server.application.*
import io.temporal.worker.Worker
import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.common.worker.WorkerService
import org.jetbrains.ifed.engine.api.server.ServerEngineFactory
import org.jetbrains.ifed.engine.factory.sandbox.server.SandboxServerEngineFactory
import org.jetbrains.ifed.executor.api.Constants
import org.jetbrains.ifed.executor.core.ExecutionActivityImpl
import org.slf4j.LoggerFactory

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
  override fun Application.httpRoutes() {}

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
