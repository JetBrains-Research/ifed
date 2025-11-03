package org.jetbrains.ifed.assigner.service

import io.ktor.server.application.*
import io.temporal.worker.Worker
import org.jetbrains.ifed.assigner.api.Constants
import org.jetbrains.ifed.assigner.core.AgentSessionWorkflowImpl
import org.jetbrains.ifed.common.starter.WorkerService
import org.slf4j.LoggerFactory

class AssignerService(ctx: AssignerContext) : WorkerService(
    serviceName = "Driver",
    port = ctx.port,
    temporalEndpoint = ctx.temporalEndpoint,
    taskQueue = Constants.ASSIGNMENT_TASK_QUEUE,
    log = LoggerFactory.getLogger(AssignerService::class.java)
) {
    override fun Application.httpRoutes() {
        // todo
    }

    override fun temporalJobs(worker: Worker) {
        worker.registerWorkflowImplementationTypes(AgentSessionWorkflowImpl::class.java)
    }
}