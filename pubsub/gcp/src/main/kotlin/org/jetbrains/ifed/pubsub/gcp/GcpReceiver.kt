package org.jetbrains.org.jetbrains.ifed.pubsub.gcp

import org.jetbrains.ifed.pubsub.Inbound
import com.google.api.gax.core.InstantiatingExecutorProvider
import com.google.api.gax.core.NoCredentialsProvider
import com.google.api.gax.grpc.GrpcTransportChannel
import com.google.api.gax.rpc.FixedHeaderProvider
import com.google.api.gax.rpc.FixedTransportChannelProvider
import com.google.cloud.pubsub.v1.AckReplyConsumer
import com.google.cloud.pubsub.v1.MessageReceiver
import com.google.cloud.pubsub.v1.Subscriber
import com.google.cloud.pubsub.v1.SubscriptionAdminClient
import com.google.cloud.pubsub.v1.SubscriptionAdminSettings
import com.google.protobuf.MessageLite
import com.google.protobuf.Parser
import com.google.pubsub.v1.ProjectSubscriptionName
import com.google.pubsub.v1.ProjectTopicName
import com.google.pubsub.v1.PubsubMessage
import com.google.pubsub.v1.PushConfig
import com.google.pubsub.v1.SubscriptionName
import io.grpc.ManagedChannelBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.util.concurrent.TimeUnit
import kotlin.use

class GcpReceiver<T : MessageLite>(
    projectId: String,
    subscriptionId: String,
    userAgent: String,
    private val parser: Parser<T>,
    concurrency: Int = 2
) : org.jetbrains.ifed.pubsub.MessageReceiver<T>, AutoCloseable {
    companion object {
        private val log = LoggerFactory.getLogger(GcpReceiver::class.java)
    }

    private var stop: (() -> Unit)? = null
    private val emulatorHost = System.getenv("PUBSUB_EMULATOR_HOST")
    private val headers = mapOf("user-agent" to userAgent)
    private val subscriptionName = ProjectSubscriptionName.of(projectId, subscriptionId)
    private val executorProvider = InstantiatingExecutorProvider.newBuilder()
        .setExecutorThreadCount(concurrency)
        .build()

    override suspend fun flow(): Flow<Inbound<T>> = callbackFlow {
        val receiver = MessageReceiver { message: PubsubMessage, consumer: AckReplyConsumer ->
            try {
                val data = message.data.toByteArray()
                val parsed = parser.parseFrom(data)
                val inbound = Inbound<T>(parsed, { consumer.ack() }, { consumer.nack() })
                val sendResult = trySend(inbound)
                if (!sendResult.isSuccess) {
                    log.error("Failed to enqueue Pub/Sub message {}, nacking. Reason={}",
                        message.messageId, sendResult.exceptionOrNull()?.message)
                    consumer.nack()
                }
            } catch (e: Throwable) {
                log.error("Failed to parse Pub/Sub message, nacking", e)
                consumer.nack()
            }
        }

        val subscriber = createSubscriber(receiver)
        withContext(Dispatchers.IO) {
            subscriber.startAsync().awaitRunning()
            log.debug("Subscriber started for {}", subscriptionName)
        }

        awaitClose {
            stop = null
            try {
                log.debug("Stopping subscriber for {}", subscriptionName)
                subscriber.stopAsync().awaitTerminated(5, TimeUnit.SECONDS)
                log.debug("Subscriber stopped for {}", subscriptionName)
            } catch (t: Throwable) {
                log.error("Error stopping subscriber for {}", subscriptionName, t)
            }
        }
    }

    override fun close() {
        stop?.invoke()
    }

    private fun createSubscriber(receiver: MessageReceiver): Subscriber {
        val builder = Subscriber.newBuilder(subscriptionName, receiver)
        if (emulatorHost != null) {
            log.info("Using emulator host for subscriber: {}", emulatorHost)
            val channel = ManagedChannelBuilder.forTarget(emulatorHost)
                .usePlaintext()
                .build()

            val channelProvider = FixedTransportChannelProvider.create(GrpcTransportChannel.create(channel))
            val credentialsProvider = NoCredentialsProvider.create()
            builder.setEndpoint(emulatorHost)
            builder.setChannelProvider(channelProvider)
            builder.setCredentialsProvider(credentialsProvider)
        }

        return builder
            .setExecutorProvider(executorProvider)
            .setHeaderProvider(FixedHeaderProvider.create(headers))
            .build()
    }
}