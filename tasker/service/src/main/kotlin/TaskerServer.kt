package org.jetbrains.ifed.tasker.service

import org.jetbrains.ifed.common.createServer

class TaskerServer(private val context: TaskerContext = TaskerContext()) : AutoCloseable {
    companion object {
        private val log = org.slf4j.LoggerFactory.getLogger(TaskerServer::class.java)
    }

    private val httpServer = createServer(context.port) { routes() }

    init {
        log.info("Context: {}", context)
    }

    fun start() {
        log.info("Starting tasker server...")
        httpServer.start(wait = false)
        log.info("Tasker server is started")
    }

    suspend fun port(): Int = httpServer.engine.resolvedConnectors().first().port

    override fun close() {
        log.info("Stopping http server...")
        httpServer.stop()
        log.info("Tasker is stopped gracefully")
    }
}