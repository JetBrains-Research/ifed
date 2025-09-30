package org.jetbrains.org.jetbrains.ifed.pubsub.gcp

import com.google.api.gax.core.NoCredentialsProvider
import com.google.api.gax.grpc.GrpcTransportChannel
import com.google.api.gax.rpc.FixedHeaderProvider
import com.google.api.gax.rpc.FixedTransportChannelProvider
import com.google.cloud.pubsub.v1.Publisher
import com.google.protobuf.MessageLite
import com.google.pubsub.v1.PubsubMessage
import com.google.pubsub.v1.TopicName
import io.grpc.ManagedChannel
import io.grpc.ManagedChannelBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.pubsub.MessageSender
import org.slf4j.LoggerFactory
import java.util.concurrent.TimeUnit

class GcpSender<T : MessageLite>(
    private val topicName: TopicName,
    userAgent: String,
    private val emulatorHost: String?,
) : MessageSender<T>, AutoCloseable {
    companion object {
        private val log = LoggerFactory.getLogger(GcpSender::class.java)
    }

    private val headers = mapOf("user-agent" to userAgent)
    private val publisher by lazy { createPublisher() }
    private var channel: ManagedChannel? = null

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

        try {
            channel?.shutdown()
            val terminated = channel?.awaitTermination(5, TimeUnit.SECONDS)
            if (!terminated!!) {
                log.warn("Channel did not terminate within timeout")
            }
        } catch (err: Throwable) {
            log.error("Error while closing channel", err)
        }
    }

    private fun createPublisher(): Publisher {
        val builder = Publisher.newBuilder(topicName)
        builder.setHeaderProvider(FixedHeaderProvider.create(headers))
        if (emulatorHost != null) {
            log.info("Using emulator host for publisher: {}", emulatorHost)
            channel = ManagedChannelBuilder.forTarget(emulatorHost) // todo: move to separate file
                .usePlaintext()
                .build()

            val channelProvider = FixedTransportChannelProvider.create(GrpcTransportChannel.create(channel))
            val credentialsProvider = NoCredentialsProvider.create()
            builder.setChannelProvider(channelProvider)
            builder.setCredentialsProvider(credentialsProvider)
            builder.setEndpoint(emulatorHost)
        }

        return builder.build()
    }
}