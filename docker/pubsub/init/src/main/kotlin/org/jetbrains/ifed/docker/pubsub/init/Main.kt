package org.jetbrains.ifed.docker.pubsub.init

import com.google.api.gax.core.NoCredentialsProvider
import com.google.api.gax.grpc.GrpcTransportChannel
import com.google.api.gax.rpc.FixedTransportChannelProvider
import com.google.cloud.pubsub.v1.TopicAdminClient
import com.google.cloud.pubsub.v1.TopicAdminSettings
import com.google.pubsub.v1.ProjectTopicName
import io.grpc.ManagedChannel
import io.grpc.ManagedChannelBuilder
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.map
import org.slf4j.LoggerFactory
import kotlin.use
import requireEnv

private val log = LoggerFactory.getLogger("PubSub.Init")

fun topicNames(projectId: String): Flow<ProjectTopicName> =
    System.getenv()
        .filterKeys { it.startsWith("TOPIC_") }
        .values
        .asFlow()
        .map { ProjectTopicName.of(projectId, it.trim()) }

suspend fun main() {
    val projectId = requireEnv("PROJECT_ID")
    val emulatorHost = requireNotNull(System.getenv("PUBSUB_EMULATOR_HOST")) {
        "PUBSUB_EMULATOR_HOST must be set"
    }

    log.info("Using emulator host for publisher: {}", emulatorHost)
    val channel: ManagedChannel = ManagedChannelBuilder.forTarget(emulatorHost)
        .usePlaintext()
        .build()

    val channelProvider = FixedTransportChannelProvider.create(GrpcTransportChannel.create(channel))
    val credentialsProvider = NoCredentialsProvider.create()
    val settings = TopicAdminSettings.newBuilder()
        .setTransportChannelProvider(channelProvider)
        .setCredentialsProvider(credentialsProvider)
        .build()

    val reqTopicId = "SOME_TOPIC"
    val topicName = ProjectTopicName.of(projectId, reqTopicId)
    TopicAdminClient.create(settings).use { admin ->
        topicNames(projectId).collect { topicName ->
            log.info("Creating topic for topic={}", topicName)
            admin.createTopic(topicName.toString())
            log.info("Created topic: $topicName")
        }
    }
}