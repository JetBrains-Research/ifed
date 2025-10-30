package org.jetbrains.ifed.aggregator.service

import io.ktor.server.application.*
import io.temporal.worker.Worker
import org.jetbrains.ifed.aggregator.api.Constants
import org.jetbrains.ifed.aggregator.core.AggregationActivityImpl
import org.jetbrains.ifed.common.starter.WorkerService
import org.slf4j.LoggerFactory

class AggregatorService(private val ctx: AggregatorContext) : WorkerService(
    serviceName = "Aggregator",
    port = ctx.port,
    temporalEndpoint = ctx.temporalEndpoint,
    taskQueue = Constants.AGGREGATION_TASK_QUEUE,
    log = LoggerFactory.getLogger(AggregatorService::class.java)
) {
    override fun Application.httpRoutes() {}

    override fun temporalJobs(worker: Worker) {
        worker.registerActivitiesImplementations(
            AggregationActivityImpl(ctx.engine)
        )
    }
}