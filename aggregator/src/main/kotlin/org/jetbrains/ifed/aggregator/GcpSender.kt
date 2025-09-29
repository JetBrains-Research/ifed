package org.jetbrains.ifed.aggregator

import com.google.api.gax.rpc.FixedHeaderProvider
import com.google.cloud.pubsub.v1.Publisher
import com.google.cloud.pubsub.v1.TopicAdminClient
import com.google.cloud.pubsub.v1.TopicAdminSettings
import com.google.protobuf.MessageLite
import com.google.pubsub.v1.ProjectTopicName
import com.google.pubsub.v1.PubsubMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit
import org.slf4j.LoggerFactory
import kotlin.use

// todo: move to package org.jetbrains.aggregator.gcp
class GcpSender<T : MessageLite>(
    projectId: String,
    topicId: String,
    userAgent: String,
) : MessageSender<T>, AutoCloseable {
    companion object {
        private val log = LoggerFactory.getLogger(GcpSender::class.java)
    }

    private val topicName = ProjectTopicName.of(projectId, topicId)
    private val headers = mapOf("user-agent" to userAgent)
    private val emulatorHost: String? = System.getenv("PUBSUB_EMULATOR_HOST")
    private val publisher: Publisher by lazy {
        val builder = Publisher.newBuilder(topicName)
        builder.setHeaderProvider(FixedHeaderProvider.create(headers))
        /*val emulatorHost = System.getenv("PUBSUB_EMULATOR_HOST")
        if (emulatorHost != null) {
            log.info("Using emulator host for publisher: {}", emulatorHost)
            val settings = PublisherStubSettings.newBuilder().setEndpoint(emulatorHost).build()
            builder.setChannelProvider(settings.transportChannelProvider)
        }*/

        builder.build()
    }

    init {
        if (emulatorHost == null) {
            log.info("Creating topic for topic={}", topicName)
            TopicAdminClient.create(TopicAdminSettings.newBuilder().build()).use { admin ->
                admin.createTopic(topicName.toString())
                log.info("Created topic: $topicName")
                /// warning: intentionally doesn't handle NOT_FOUND, because in test env topics MUST BE always new
            }
        }
    }

    override suspend fun send(message: T) {
        log.debug("Publishing message to topic={} payload={}", topicName, message)
        val pubsubMessage = PubsubMessage.newBuilder().setData(message.toByteString()).build()
        val publishFuture = publisher.publish(pubsubMessage)
        return withContext(Dispatchers.IO) { publishFuture.get() }
    }

    override fun close() {
        try {
            log.debug("Shutting down Pub/Sub publisher for topic={}", topicName)
            publisher.shutdown()
            val terminated = publisher.awaitTermination(5, TimeUnit.SECONDS)
            if (!terminated) {
                log.warn("Publisher for topic={} did not terminate within timeout", topicName)
            }
        } catch (err: Throwable) {
            log.error("Error while closing publisher for topic={}", topicName, err)
        }
    }
}