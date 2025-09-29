package org.jetbrains.ifed.pubsub.gcp.init

import com.google.cloud.pubsub.v1.SubscriptionAdminClient
import com.google.cloud.pubsub.v1.SubscriptionAdminSettings
import com.google.pubsub.v1.PushConfig
import com.google.pubsub.v1.Subscription
import com.google.pubsub.v1.SubscriptionName
import com.google.pubsub.v1.TopicName
import org.slf4j.LoggerFactory

class SubscriptionFactory(val context: PubSubContext) : AutoCloseable {
    companion object {
        private val log = LoggerFactory.getLogger(SubscriptionFactory::class.java)
    }

    val settings: SubscriptionAdminSettings = SubscriptionAdminSettings.newBuilder()
        .setTransportChannelProvider(context.channelProvider)
        .setCredentialsProvider(context.credentialsProvider)
        .build()

    val admin: SubscriptionAdminClient = SubscriptionAdminClient.create(settings)

    fun create(subscriptionId: String): Subscription {
        val topicId = subscriptionId.removeSuffix("-sub")
        val topicName = TopicName.of(context.projectId, topicId)
        val subscriptionName = SubscriptionName.of(context.projectId, subscriptionId)
        log.info("Creating subscription {}", subscriptionName)
        val sub = admin.createSubscription(
            subscriptionName,
            topicName,
            PushConfig.getDefaultInstance(),
            0
        )

        log.info("Done.")
        return sub
    }

    override fun close() {
        admin.close()
    }
}