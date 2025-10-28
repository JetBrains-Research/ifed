package org.jetbrains.ifed.aggregator.service

import io.temporal.client.WorkflowClient
import io.temporal.serviceclient.WorkflowServiceStubs
import io.temporal.serviceclient.WorkflowServiceStubsOptions
import io.temporal.worker.WorkerFactory
import org.jetbrains.ifed.aggregator.api.Constants
import org.jetbrains.ifed.aggregator.core.AggregationActivityImpl
import org.jetbrains.ifed.common.createServer
import org.slf4j.LoggerFactory
import java.util.concurrent.TimeUnit

class AggregatorStarter(private val ctx: AggregatorContext) : AutoCloseable {
    companion object {
        private val log = LoggerFactory.getLogger(AggregatorStarter::class.java)
    }

    private val factory = createWorkerFactory(ctx.temporalEndpoint)
    private val worker = factory.newWorker(Constants.AGGREGATION_TASK_QUEUE)
    private val httpServer = createServer(ctx.port)

    fun start() {
        log.info("Starting Temporal worker")
        worker.registerActivitiesImplementations(AggregationActivityImpl(ctx.engine))
        factory.start().also { log.info("Temporal worker started") }
        httpServer.start(wait = false).also { log.info("Http server started") }
    }

    suspend fun port(): Int = httpServer.engine.resolvedConnectors().first().port

    fun stop() {
        httpServer.stop().also { log.info("Http server stopped") }
        factory.shutdown()
        factory.awaitTermination(10, TimeUnit.SECONDS).also { log.info("Temporal worker stopped") }
        log.info("Aggregator is stopped gracefully")
    }

    private fun createWorkerFactory(serverEndpoint: String): WorkerFactory {
        val service = WorkflowServiceStubs.newServiceStubs(
            WorkflowServiceStubsOptions.newBuilder()
                .setTarget(serverEndpoint)
                // todo: set ssl
                .build()
        )

        val client = WorkflowClient.newInstance(service)
        return WorkerFactory.newInstance(client)
    }

    override fun close() {
        try {
            stop()
        } catch (e: Exception) {
            log.error("Error while closing aggregator", e)
        }
    }
}