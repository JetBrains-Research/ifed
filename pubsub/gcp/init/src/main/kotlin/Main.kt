package org.jetbrains.ifed.pubsub.gcp.init

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.map
import org.jetbrains.ifed.common.requireEnv
import org.jetbrains.ifed.pubsub.gcp.GcpChannel

fun parseTopics(): Flow<String> =
    System.getenv()
        .filterKeys { it.startsWith("TOPIC_") }
        .values
        .asFlow()
        .map { it.trim() }

suspend fun main() {
    GcpChannel(requireEnv("PUBSUB_EMULATOR_HOST")).use { channel ->
        val context = PubSubContext(
            channel,
            requireEnv("PROJECT_ID"),
        )

        TopicFactory(context).use { topics ->
            SubscriptionFactory(context).use { subscriptions ->
                parseTopics().collect {
                    topics.create(it)
                    subscriptions.create(it, it)
                }
            }
        }
    }
}