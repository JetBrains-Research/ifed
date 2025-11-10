package org.jetbrains.ifed.common.worker

import io.ktor.server.application.*
import io.ktor.server.plugins.callid.*
import io.ktor.server.plugins.calllogging.*
import io.ktor.server.request.*
import io.temporal.client.WorkflowClient
import io.temporal.serviceclient.WorkflowServiceStubs
import io.temporal.serviceclient.WorkflowServiceStubsOptions
import io.temporal.worker.Worker
import io.temporal.worker.WorkerFactory
import org.jetbrains.ifed.common.server.createServer
import org.slf4j.Logger
import org.slf4j.event.Level
import java.util.*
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
        // todo: move to common place
        install(CallId) {
            generate { UUID.randomUUID().toString() }
            verify { it.isNotEmpty() }
        }

        install(CallLogging) {
            level = Level.INFO
            callIdMdc("request-id")
            format { call ->
                val status = call.response.status()
                val httpMethod = call.request.httpMethod.value
                val uri = call.request.uri
                "Status: $status, HTTP method: $httpMethod, URI: $uri"
            }
            filter { call -> call.request.path() != "/" }
        }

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
        val service = WorkflowServiceStubs.newServiceStubs(
            WorkflowServiceStubsOptions.newBuilder()
                .setTarget(serverEndpoint)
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