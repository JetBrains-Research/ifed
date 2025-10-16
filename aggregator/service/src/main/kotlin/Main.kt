package org.jetbrains.ifed.aggregator.service

import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.cio.*
import io.ktor.server.engine.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.*
import org.jetbrains.ifed.common.requireEnv
import org.jetbrains.ifed.objectStorage.factory.ObjectStorageType
import org.jetbrains.ifed.objectStorage.factory.StorageContext
import org.slf4j.LoggerFactory
import sun.misc.Signal

private val log = LoggerFactory.getLogger("Aggregator")

fun AggregationContext.Companion.fromEnv() = AggregationContext(
    projectId = requireEnv("PROJECT_ID"),
    statusTopicId = requireEnv("TOPIC_AGGREGATOR_STATUS"),
    requestTopicId = requireEnv("TOPIC_AGGREGATOR_REQUEST"),
    port = requireEnv("PORT").toInt(),
    pubsubEndpoint = System.getenv("PUBSUB_EMULATOR_HOST"),
    concurrency = System.getenv("READ_CONCURRENCY")?.toInt() ?: Runtime.getRuntime().availableProcessors(),
    storage = StorageContext(
        type = ObjectStorageType.valueOf(requireEnv("STORAGE_TYPE")),
        prefix = System.getenv("STORAGE_PREFIX"),
        bucketName = System.getenv("STORAGE_BUCKET_AGGREGATOR"),
        projectId = requireEnv("PROJECT_ID"),
        endpoint = System.getenv("STORAGE_EMULATOR_HOST"),
    ),
    engine = EngineContext(
        batchSize = System.getenv("ENGINE_BATCH_SIZE")?.toInt() ?: 1,
    )
)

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
    val context = AggregationContext.fromEnv()
    log.info("Aggregator context: {}", context)
    val aggregationJob = launch(SupervisorJob() + Dispatchers.Default) {
        AggregationProcess(context).use { it.run() }
    }

    val shutdown = CompletableDeferred<Unit>()
    Signal.handle(Signal("TERM")) {
        shutdown.complete(Unit)
    }

    val httpServer = createServer(context.port)
    httpServer.start(wait = false)
    shutdown.await()
    log.info("Stopping http server...")
    httpServer.stop()
    log.info("Stopping aggregation job...")
    aggregationJob.cancelAndJoin()
    log.info("Aggregator is stopped gracefully")
}
