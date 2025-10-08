package org.jetbrains.ifed.pubsub.gcp

import com.google.api.gax.core.NoCredentialsProvider
import com.google.api.gax.rpc.FixedHeaderProvider
import com.google.cloud.pubsub.v1.Publisher
import com.google.protobuf.MessageLite
import com.google.pubsub.v1.PubsubMessage
import com.google.pubsub.v1.TopicName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.pubsub.MessageSender
import org.slf4j.LoggerFactory
import java.util.concurrent.TimeUnit

class GcpSender<T : MessageLite>(
    projectId: String,
    topicId: String,
    userAgent: String,
    private val channel: GcpChannel?,
) : MessageSender<T>, AutoCloseable {
    companion object {
        private val log = LoggerFactory.getLogger(GcpSender::class.java)
    }

    private val topicName = TopicName.of(projectId, topicId)
    private val headers = mapOf("user-agent" to userAgent)
    private val publisher by lazy { createPublisher() }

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

    private fun createPublisher(): Publisher {
        val builder = Publisher.newBuilder(topicName)
        builder.setHeaderProvider(FixedHeaderProvider.create(headers))
        channel?.let {
            builder.setChannelProvider(it.provider)
            builder.setCredentialsProvider(NoCredentialsProvider.create())
            builder.setEndpoint(it.endpoint)
        }

        return builder.build()
    }
}