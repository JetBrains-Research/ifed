package org.jetbrains.ifed.aggregator

import com.google.api.gax.core.NoCredentialsProvider
import com.google.api.gax.grpc.GrpcTransportChannel
import com.google.api.gax.rpc.FixedTransportChannelProvider
import com.google.cloud.pubsub.v1.TopicAdminClient
import com.google.cloud.pubsub.v1.TopicAdminSettings
import com.google.pubsub.v1.ProjectTopicName
import io.grpc.ManagedChannel
import io.grpc.ManagedChannelBuilder
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.withContext
import org.jetbrains.aggregator.api.AggregationNotification
import org.jetbrains.aggregator.api.AggregationRequest
import org.jetbrains.aggregator.api.AggregationSuccess
import org.slf4j.LoggerFactory
import requireEnv
import kotlin.use

/* TODO
- make pubsub emulator
- make a tool, that send message to emulator and prints output message

= for production
- configure dead-letter topic
- configure ack timeout
 */

private val log = LoggerFactory.getLogger("App")

suspend fun processAggregationRequests(
    requests: MessageReceiver<AggregationRequest>,
    notifies: MessageSender<AggregationNotification>,
) {
    requests.flow()
        .buffer()
        .collect { req -> withContext(NonCancellable) {
            log.info("[Aggregator] Received request: {}", req.msg.requestId)
            try {
                // todo: logic
                req.ack()
            } catch (t: Throwable) {
                log.error("Failed to process request {}", req.msg.requestId, t)
                req.nack()
                return@withContext
            }

            val notification = AggregationNotification.newBuilder()
                .setRequestId(req.msg.requestId)
                .setSuccess(AggregationSuccess.newBuilder().build())
                .build()
            try {
                notifies.send(notification)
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
    val reqTopicId = requireEnv("TOPIC_AGGREGATOR_IN")
    val notifyTopicId = requireEnv("TOPIC_AGGREGATOR_OUT")
    val subscriptionId = requireEnv("SUBSCRIPTION_AGGREGATOR_IN")
    val userAgent = "ifed-aggregator"
    val port = requireEnv("PORT").toInt()

    log.info(
        "Starting Aggregator on port={} with Pub/Sub reqTopic={} notifyTopic={} subscription={}",
        port, reqTopicId, notifyTopicId, subscriptionId
    )


    // test
    val topicName = ProjectTopicName.of(projectId, reqTopicId)
    //val headers = mapOf("user-agent" to userAgent)
    // val emulatorHost: String? = System.getenv("PUBSUB_EMULATOR_HOST")




    //val builder = Publisher.newBuilder(topicName)
    //builder.setHeaderProvider(FixedHeaderProvider.create(headers))
    val emulatorHost = System.getenv("PUBSUB_EMULATOR_HOST")
    if (emulatorHost != null) {
        log.info("Using emulator host for publisher: {}", emulatorHost)
        val channel: ManagedChannel = ManagedChannelBuilder.forTarget(emulatorHost)
            .usePlaintext()
            .build()

        val channelProvider = FixedTransportChannelProvider.create(GrpcTransportChannel.create(channel))
        val credentialsProvider = NoCredentialsProvider.create()
        val settings = TopicAdminSettings.newBuilder()
            .setTransportChannelProvider(channelProvider)
            .setCredentialsProvider(credentialsProvider)
            .build()

        log.info("Creating topic for topic={}", topicName)
        TopicAdminClient.create(settings).use { admin ->
            admin.createTopic(topicName.toString())
            log.info("Created topic: $topicName")
        }
    }

    /*val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val job = appScope.launch {
        val thisJob = coroutineContext[Job]!!
        val reqParser = AggregationRequest.parser()
        val requests = org.jetbrains.ifed.aggregator.GcpReceiver<AggregationRequest>(projectId, subscriptionId, notifyTopicId, userAgent, reqParser)
        thisJob.invokeOnCompletion { requests.close() }

        val notifies = org.jetbrains.ifed.aggregator.GcpSender<AggregationNotification>(projectId, reqTopicId, userAgent)
        thisJob.invokeOnCompletion { notifies.close() }

        org.jetbrains.ifed.aggregator.processAggregationRequests(requests, notifies)
    }

    org.jetbrains.ifed.aggregator.runServer(port)
    job.cancel()
    runBlocking { job.join() }*/
}
