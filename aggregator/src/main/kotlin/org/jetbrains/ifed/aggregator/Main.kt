package org.jetbrains.ifed.aggregator

import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import requireEnv
import kotlin.coroutines.cancellation.CancellationException

/* TODO
- make a tool, that send message to emulator and prints output message

= for production
- configure dead-letter topic
- configure ack timeout
 */

private val log = LoggerFactory.getLogger("App")

fun AggregationContext.Companion.fromEnv() = AggregationContext(
    projectId = requireEnv("PROJECT_ID"),
    statusTopicId = requireEnv("TOPIC_AGGREGATOR_STATUS"),
    requestSubscriptionId = requireEnv("SUBSCRIPTION_AGGREGATOR_REQUEST"),
    userAgent = requireEnv("AGGREGATOR_USER_AGENT"),
    port = requireEnv("PORT").toInt(),
)

fun startServer(port: Int) = embeddedServer(Netty, port = port) {
        install(ContentNegotiation) {
            json()
        }
        routing {
            get("/") {
                call.respondText("Ok")
            }
        }
    }.start(wait = false)

suspend fun main(): Unit = coroutineScope {
    log.info("Starting Aggregator")
    val context = AggregationContext.fromEnv()
    log.info("Aggregator context: {}", context)
    val httpServer = startServer(context.port)
    val aggregationJob = launch(SupervisorJob() + Dispatchers.Default) {
        AggregationProcess(context).use { it.run() }
    }

    try {
        awaitCancellation()
    } catch (_: CancellationException) {
        log.info("Aggregator is cancelled")
    } finally {
        httpServer.stop(1000, 2000)
        aggregationJob.join()
        log.info("Aggregator server is stopped gracefully")
    }
}
