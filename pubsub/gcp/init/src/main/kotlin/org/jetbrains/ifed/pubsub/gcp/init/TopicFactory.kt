package org.jetbrains.ifed.pubsub.gcp.init

import com.google.cloud.pubsub.v1.TopicAdminClient
import com.google.cloud.pubsub.v1.TopicAdminSettings
import com.google.pubsub.v1.Topic
import com.google.pubsub.v1.TopicName

class TopicFactory(val context: PubSubContext) : AutoCloseable {
    companion object {
        private val log = org.slf4j.LoggerFactory.getLogger(TopicFactory::class.java)
    }

    private val settings = TopicAdminSettings.newBuilder()
        .setTransportChannelProvider(context.channelProvider)
        .setCredentialsProvider(context.credentialsProvider)
        .build()

    private val admin = TopicAdminClient.create(settings)

    fun create(topicId: String): Topic {
        val topicName = TopicName.of(context.projectId, topicId)
        log.info("Creating topic {}", topicName)
        val topic = admin.createTopic(topicName)
        log.info("Done.")
        return topic
    }

    override fun close() {
        admin.close()
    }
}