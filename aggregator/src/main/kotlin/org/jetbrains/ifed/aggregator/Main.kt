package org.jetbrains.ifed.aggregator

import org.jetbrains.ifed.pubsub.MessageReceiver
import org.jetbrains.ifed.pubsub.MessageSender
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.jetbrains.aggregator.api.AggregationNotification
import org.jetbrains.aggregator.api.AggregationRequest
import org.jetbrains.aggregator.api.AggregationSuccess
import org.jetbrains.org.jetbrains.ifed.pubsub.gcp.GcpReceiver
import org.jetbrains.org.jetbrains.ifed.pubsub.gcp.GcpSender
import org.slf4j.LoggerFactory
import requireEnv

/* TODO
- make a tool, that send message to emulator and prints output message

= for production
- configure dead-letter topic
- configure ack timeout
 */

private val log = LoggerFactory.getLogger("App")

suspend fun process(request: MessageReceiver<AggregationRequest>, status: MessageSender<AggregationNotification>) {
    request.flow()
        .buffer()
        .collect { req -> withContext(NonCancellable) {
            log.info("[Aggregator] Received request: {}", req.msg.requestId)
            try {
                // todo: logic
                req.ack()
            } catch (t: Throwable) {
                log.error("Failed to org.jetbrains.ifed.aggregator.process request {}", req.msg.requestId, t)
                req.nack()
                return@withContext
            }

            val notification = AggregationNotification.newBuilder()
                .setRequestId(req.msg.requestId)
                .setSuccess(AggregationSuccess.newBuilder().build())
                .build()
            try {
                status.send(notification)
            } catch (t: Throwable) {
                log.error("Failed to send notification for request={}", req.msg.requestId, t)
            }
        } }
}

fun runServer(port: Int) {
    embeddedServer(Netty, port = port) {
        install(ContentNegotiation) {
            json()
        }
        routing {
            get("/") {
                call.respondText("Ok")
            }
        }
    }.start(wait = true)
}

fun main() {
    log.info("Starting Aggregator")
    val projectId = requireEnv("PROJECT_ID")
    val statusTopicId = requireEnv("TOPIC_AGGREGATION_STATUS")
    val requestSubscriptionId = requireEnv("SUBSCRIPTION_AGGREGATION_REQUEST")
    val userAgent = "ifed-aggregator"
    val port = requireEnv("PORT").toInt()
    log.info(
        "Starting Aggregator on port={} with Pub/Sub topic={} subscription={}",
        port, statusTopicId, requestSubscriptionId
    )

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val job = appScope.launch {
        val reqParser = AggregationRequest.parser()
        GcpReceiver<AggregationRequest>(projectId, requestSubscriptionId, userAgent, reqParser).use { request ->
            GcpSender<AggregationNotification>(projectId, statusTopicId, userAgent).use { status ->
                process(request, status)
            }
        }
    }

    runServer(port)
    job.cancel()
    runBlocking { job.join() }
}
