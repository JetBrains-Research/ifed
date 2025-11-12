package org.jetbrains.ifed.common.worker

import io.grpc.ManagedChannel
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder
import io.ktor.server.application.*
import io.temporal.client.WorkflowClient
import io.temporal.serviceclient.WorkflowServiceStubs
import io.temporal.serviceclient.WorkflowServiceStubsOptions
import io.temporal.worker.Worker
import io.temporal.worker.WorkerFactory
import org.jetbrains.ifed.common.server.createServer
import org.slf4j.Logger
import java.util.concurrent.TimeUnit

abstract class WorkerService(
    private val serviceName: String,
    port: Int,
    private val temporalEndpoint: String,
    private val taskQueue: String,
    protected val log: Logger,
) : AutoCloseable {
    abstract fun Application.httpRoutes()
    abstract fun temporalJobs(worker: Worker)

    protected val client = createWorkflowClient(temporalEndpoint)
    private val factory = WorkerFactory.newInstance(client)
    private val httpServer = createServer(port) {
        httpRoutes()
    }

    fun start() {
        val worker = factory.newWorker(taskQueue)
        temporalJobs(worker)

        log.info("Starting $serviceName")
        log.info("Starting Temporal worker")
        factory.start()
        log.info("Starting Http server")
        httpServer.start(wait = false)
        log.info("Temporal worker is connected to $temporalEndpoint")
    }

    suspend fun port(): Int = httpServer.engine.resolvedConnectors().first().port

    fun stop() {
        httpServer.stop().also { log.info("Http server stopped") }
        factory.shutdown()
        factory.awaitTermination(10, TimeUnit.SECONDS).also { log.info("Temporal worker stopped") }
        log.info("$serviceName is stopped gracefully")
    }

    private fun createWorkflowClient(serverEndpoint: String): WorkflowClient {
        log.info("Creating Workflow client for Temporal server at $serverEndpoint")
        val (host, port) = serverEndpoint.split(":")
        val channel: ManagedChannel = NettyChannelBuilder
            .forAddress(host, port.toInt())
            .usePlaintext()
            .build()

        val service = WorkflowServiceStubs.newServiceStubs(
            WorkflowServiceStubsOptions.newBuilder()
                .setChannel(channel)
                // todo: set ssl
                .build()
        )

        return WorkflowClient.newInstance(service)
    }

    override fun close() {
        try {
            stop()
        } catch (e: Exception) {
            log.error("Error while closing $serviceName", e)
        }
    }
}