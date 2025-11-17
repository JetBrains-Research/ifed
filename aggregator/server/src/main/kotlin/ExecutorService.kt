package org.jetbrains.ifed.aggregator.service

import io.ktor.server.application.*
import io.temporal.worker.Worker
import org.jetbrains.ifed.aggregator.api.Constants
import org.jetbrains.ifed.aggregator.core.ExecutionActivityImpl
import org.jetbrains.ifed.common.worker.WorkerService
import org.slf4j.LoggerFactory

class ExecutorService(private val ctx: ExecutionContext) : WorkerService(
  serviceName = "Executor",
  port = ctx.port,
  temporalEndpoint = ctx.temporalEndpoint,
  taskQueue = Constants.EXECUTION_TASK_QUEUE, // todo: rename Aggregator to Executor
  log = LoggerFactory.getLogger(ExecutorService::class.java)
) {
  override fun Application.httpRoutes() {}

  override fun temporalJobs(worker: Worker) {
    worker.registerActivitiesImplementations(
      ExecutionActivityImpl(ctx.engine)
    )
  }
}
