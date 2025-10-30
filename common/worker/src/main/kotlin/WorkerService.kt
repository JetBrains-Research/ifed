package org.jetbrains.ifed.common.starter

//import com.sun.org.slf4j.internal.Logger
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
    private val port: Int,
    private val temporalEndpoint: String,
    private val taskQueue: String,
    private val log: Logger,
) : AutoCloseable {
    abstract fun Application.httpRoutes()
    abstract fun temporalJobs(worker: Worker)

    private val factory = createWorkerFactory(temporalEndpoint).also {
        val worker = it.newWorker(taskQueue)
        temporalJobs(worker)
    }

    private val httpServer = createServer(port) { httpRoutes() }

    fun start() {
        log.info("Starting $serviceName")
        log.info("Starting Temporal worker")
        factory.start()
        log.info("HTTP server started on port $port")
        log.info("Starting HTTP server")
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
            log.error("Error while closing $serviceName", e)
        }
    }
}