package org.jetbrains.ifed.executor.service

import io.ktor.server.application.*
import io.temporal.worker.Worker
import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.common.worker.WorkerService
import org.jetbrains.ifed.engine.api.server.ServerEngineFactory
import org.jetbrains.ifed.engine.factory.sandbox.server.SandboxServerEngineConfig
import org.jetbrains.ifed.engine.factory.sandbox.server.SandboxServerEngineFactory
import org.jetbrains.ifed.engine.sandbox.isolation.api.IsolationConfig
import org.jetbrains.ifed.engine.sandbox.pool.WorkerPoolConfig
import org.jetbrains.ifed.executor.api.Constants
import org.jetbrains.ifed.executor.core.ExecutionActivityImpl
import org.slf4j.LoggerFactory
import java.time.Duration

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
    val factory = SandboxServerEngineFactory(
      SandboxServerEngineConfig(
        tffBatchSize = ctx.batchSize,
        pool = WorkerPoolConfig(
          workerCount = ctx.workerCount,
          idleTimeout = Duration.ofMinutes(10),
        ),
        isolation = IsolationConfig(
          memoryLimitMb = ctx.memoryLimitMb,
          cpuLimit = ctx.cpuLimit,
        ),
      )
    )

    engines = factory
    runBlocking { factory.start() }
    worker.registerActivitiesImplementations(
      ExecutionActivityImpl(engines = factory, tmpDir = ctx.tmpDir)
    )
  }

  override fun close() {
    engines?.close()
    super.close()
  }
}
