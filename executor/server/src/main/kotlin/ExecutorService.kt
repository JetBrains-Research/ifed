package org.jetbrains.ifed.executor.service

import io.ktor.server.application.*
import io.temporal.worker.Worker
import org.jetbrains.ifed.common.worker.WorkerService
import org.jetbrains.ifed.engine.api.server.ServerEngineFactory
import org.jetbrains.ifed.engine.factory.inproc.server.InprocServerEngineFactory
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
  override fun Application.httpRoutes() {}

  override fun temporalJobs(worker: Worker) {
    worker.registerActivitiesImplementations(
      ExecutionActivityImpl(
        engines = InprocServerEngineFactory(ctx.engine).also { engines = it },
        tmpDir = ctx.tmpDir,
      )
    )
  }

  override fun close() {
    engines?.close()
    super.close()
  }
}
