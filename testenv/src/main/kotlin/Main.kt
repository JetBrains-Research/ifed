package org.jetbrains.ifed.testenv

import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.map
import org.jetbrains.ifed.common.requireEnv
import org.jetbrains.ifed.objectStorage.gcp.init.BucketFactory
import org.jetbrains.ifed.pubsub.gcp.GcpChannel
import org.jetbrains.ifed.pubsub.gcp.init.PubSubContext
import org.jetbrains.ifed.pubsub.gcp.init.SubscriptionFactory
import org.jetbrains.ifed.pubsub.gcp.init.TopicFactory

fun scanForTopics() = System.getenv()
    .filterKeys { it.startsWith("TOPIC_") }
    .values
    .asFlow()
    .map { it.trim() }

fun scanForBuckets() = System.getenv()
    .filterKeys { it.startsWith("STORAGE_BUCKET_") }
    .values
    .asFlow()
    .map { it.trim() }

suspend fun main() {
    val pubsubEmulatorHost = requireEnv("PUBSUB_EMULATOR_HOST")
    val projectId = requireEnv("PROJECT_ID")
    GcpChannel(pubsubEmulatorHost).use { channel ->
        val context = PubSubContext(
            channel,
            projectId,
        )

        TopicFactory(context).use { topics ->
            SubscriptionFactory(context).use { subscriptions ->
                scanForTopics().collect {
                    topics.create(it)
                    subscriptions.create(it, it)
                }
            }
        }
    }

    val storageEmulatorHost = requireEnv("STORAGE_EMULATOR_HOST")
    val buckets = BucketFactory(projectId, storageEmulatorHost)
    scanForBuckets().collect { buckets.create(it) }
}