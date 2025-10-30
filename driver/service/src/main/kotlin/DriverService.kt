package org.jetbrains.ifed.driver.service

import io.ktor.server.application.*
import io.temporal.worker.Worker
import org.jetbrains.ifed.common.starter.WorkerService
import org.jetbrains.ifed.driver.api.Constants
import org.jetbrains.ifed.driver.core.FederatedIterationWorkflowImpl
import org.jetbrains.ifed.driver.core.FederatedTaskWorkflowImpl
import org.slf4j.LoggerFactory

class DriverService(ctx: DriverContext) : WorkerService(
    serviceName = "Driver",
    port = ctx.port,
    temporalEndpoint = ctx.temporalEndpoint,
    taskQueue = Constants.DRIVER_TASK_QUEUE,
    log = LoggerFactory.getLogger(DriverService::class.java)
) {
    override fun Application.httpRoutes() {}

    override fun temporalJobs(worker: Worker) {
        worker.registerWorkflowImplementationTypes(
            FederatedTaskWorkflowImpl::class.java,
            FederatedIterationWorkflowImpl::class.java,
        )
    }
}