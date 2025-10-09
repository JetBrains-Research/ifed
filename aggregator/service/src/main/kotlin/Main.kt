package org.jetbrains.ifed.aggregator.service

import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.*
import org.jetbrains.ifed.common.requireEnv
import org.jetbrains.ifed.objectStorage.factory.ObjectStorageType
import org.jetbrains.ifed.objectStorage.factory.StorageContext
import org.slf4j.LoggerFactory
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
    requestTopicId = requireEnv("TOPIC_AGGREGATOR_REQUEST"),
    userAgent = requireEnv("AGGREGATOR_USER_AGENT"),
    port = requireEnv("PORT").toInt(),
    pubsubEndpoint = System.getenv("PUBSUB_EMULATOR_HOST"),
    concurrency = System.getenv("READ_CONCURRENCY")?.toInt() ?: Runtime.getRuntime().availableProcessors(),
    storage = StorageContext(
        type = ObjectStorageType.valueOf(requireEnv("STORAGE_TYPE")),
        prefix = System.getenv("STORAGE_PREFIX"),
        bucketName = System.getenv("STORAGE_BUCKET"),
        projectId = requireEnv("PROJECT_ID"),
        endpoint = System.getenv("STORAGE_EMULATOR_HOST"),
    ),
    engine = EngineContext(
        batchSize = System.getenv("ENGINE_BATCH_SIZE")?.toInt() ?: 1,
    )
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
