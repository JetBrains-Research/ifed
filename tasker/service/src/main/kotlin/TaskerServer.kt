package org.jetbrains.ifed.tasker.service

import org.jetbrains.ifed.common.createServer
import org.jetbrains.ifed.tasker.api.service.ComputationCore

class TaskerServer(
    private val core: ComputationCore,
    port: Int = 0,
) : AutoCloseable {
    companion object {
        private val log = org.slf4j.LoggerFactory.getLogger(TaskerServer::class.java)
    }

    private val httpServer = createServer(port) { routes(core) }

    init {
        httpServer.start(wait = false)
        log.info("Tasker server is started")
    }

    suspend fun port(): Int = httpServer.engine.resolvedConnectors().first().port

    override fun close() {
        httpServer.stop()
        log.info("Tasker server is stopped gracefully")
    }
}