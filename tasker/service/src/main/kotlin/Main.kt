package org.jetbrains.ifed.tasker.service

import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.cio.*
import io.ktor.server.engine.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import org.jetbrains.ifed.common.requireEnv
import org.slf4j.LoggerFactory
import sun.misc.Signal

private val log = LoggerFactory.getLogger("Tasker")

fun TaskerContext.Companion.fromEnv() = TaskerContext(
    port = requireEnv("PORT").toInt(),
)

// todo: move to common
fun createServer(port: Int) = embeddedServer(CIO, port = port) {
    install(ContentNegotiation) {
        json()
    }
    routing {
        get("/") {
            call.respondText("Ok")
        }
    }
}

suspend fun main(): Unit = coroutineScope {
    log.info("Starting Aggregator")
    val context = TaskerContext.fromEnv()
    log.info("Tasker context: {}", context)

    val shutdown = CompletableDeferred<Unit>()
    Signal.handle(Signal("TERM")) {
        shutdown.complete(Unit)
    }

    val httpServer = createServer(context.port)
    httpServer.start(wait = false)
    shutdown.await()
    log.info("Stopping http server...")
    httpServer.stop()
    log.info("Tasker is stopped gracefully")
}
