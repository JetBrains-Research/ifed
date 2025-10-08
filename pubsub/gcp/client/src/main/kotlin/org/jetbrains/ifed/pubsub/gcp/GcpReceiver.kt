package org.jetbrains.ifed.pubsub.gcp

import com.google.api.gax.core.InstantiatingExecutorProvider
import com.google.api.gax.core.NoCredentialsProvider
import com.google.api.gax.rpc.FixedHeaderProvider
import com.google.cloud.pubsub.v1.AckReplyConsumer
import com.google.cloud.pubsub.v1.MessageReceiver
import com.google.cloud.pubsub.v1.Subscriber
import com.google.protobuf.MessageLite
import com.google.protobuf.Parser
import com.google.pubsub.v1.PubsubMessage
import com.google.pubsub.v1.SubscriptionName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.pubsub.Inbound
import org.slf4j.LoggerFactory
import java.util.concurrent.TimeUnit

class GcpReceiver<T : MessageLite>(
    projectId: String,
    subscriptionId: String,
    userAgent: String,
    private val parser: Parser<T>,
    private val channel: GcpChannel?,
    concurrency: Int
) : org.jetbrains.ifed.pubsub.MessageReceiver<T>, AutoCloseable {
    companion object {
        private val log = LoggerFactory.getLogger(GcpReceiver::class.java)
    }
    
    private val subscriptionName = SubscriptionName.of(projectId, subscriptionId)
    private val headers = mapOf("user-agent" to userAgent)
    private var subscriber: Subscriber? = null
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
                    log.error(
                        "Failed to enqueue Pub/Sub message {}, nacking. Reason={}",
                        message.messageId, sendResult.exceptionOrNull()?.message
                    )
                    consumer.nack()
                }
            } catch (e: Throwable) {
                log.error("Failed to parse Pub/Sub message, nacking", e)
                consumer.nack()
            }
        }

        subscriber = createSubscriber(receiver)
        withContext(Dispatchers.IO) {
            subscriber?.startAsync()?.awaitRunning()
            log.debug("Subscriber started for {}", subscriptionName)
        }

        awaitClose { cancel() }
    }

    override fun close() {
        try {
            log.debug("Stopping subscriber for {}", subscriptionName)
            subscriber?.stopAsync()?.awaitTerminated(5, TimeUnit.SECONDS)
            log.debug("Subscriber stopped for {}", subscriptionName)
        } catch (t: Throwable) {
            log.error("Error stopping subscriber for {}", subscriptionName, t)
        }
    }

    private fun createSubscriber(receiver: MessageReceiver): Subscriber {
        val builder = Subscriber.newBuilder(subscriptionName.toString(), receiver)
        channel?.let {
            builder.setChannelProvider(it.provider)
            builder.setCredentialsProvider(NoCredentialsProvider.create())
            builder.setEndpoint(it.endpoint)
        }

        return builder
            .setExecutorProvider(executorProvider)
            .setHeaderProvider(FixedHeaderProvider.create(headers))
            .build()
    }
}