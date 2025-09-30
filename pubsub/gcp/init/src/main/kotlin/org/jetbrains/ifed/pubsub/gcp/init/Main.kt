package org.jetbrains.ifed.pubsub.gcp.init

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.map
import org.jetbrains.org.jetbrains.ifed.pubsub.gcp.GcpEmulatorChannel
import requireEnv

fun parseTopics(): Flow<String> =
    System.getenv()
        .filterKeys { it.startsWith("TOPIC_") }
        .values
        .asFlow()
        .map { it.trim() }

fun parseSubscriptions(): Flow<String> =
    System.getenv()
        .filterKeys { it.startsWith("SUBSCRIPTION_") }
        .values
        .asFlow()
        .map { it.trim() }

suspend fun main() {
    GcpEmulatorChannel(requireEnv("PUBSUB_EMULATOR_HOST")).use { channel ->
        val context = PubSubContext(
            channel,
            requireEnv("PROJECT_ID"),
        )

        TopicFactory(context).use { factory -> parseTopics().collect { factory.create(it) } }
        SubscriptionFactory(context).use { factory ->
            parseSubscriptions().collect { subscriptionId ->
                // name magic: for convenience, we assume that subscription name is topic name + "-sub"
                val topicId = subscriptionId.removeSuffix("-sub")
                factory.create(topicId, subscriptionId)
            }
        }
    }
}