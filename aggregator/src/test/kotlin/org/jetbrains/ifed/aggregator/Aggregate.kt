package org.jetbrains.ifed.aggregator

// Kotlin
import com.google.pubsub.v1.SubscriptionName
import com.google.pubsub.v1.TopicName
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.jetbrains.aggregator.api.AggregationRequest
import org.jetbrains.aggregator.api.AggregationStatus
import org.jetbrains.ifed.pubsub.gcp.init.PubSubContext
import org.jetbrains.ifed.pubsub.gcp.init.SubscriptionFactory
import org.jetbrains.ifed.pubsub.gcp.init.TopicFactory
import org.jetbrains.org.jetbrains.ifed.pubsub.gcp.GcpReceiver
import org.jetbrains.org.jetbrains.ifed.pubsub.gcp.GcpSender
import org.junit.jupiter.api.Test
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.testcontainers.containers.ComposeContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.io.File

@Testcontainers
class AggregatorTest {
    companion object {
        const val PUBSUB_SERVICE = "pubsub-broker"
        const val PUBSUB_PORT = 60000
        const val PROJECT_ID = "test-project"

        val projectDir = requireNotNull(System.getProperty("projectDir"))
        val rootDir: File = File(projectDir).parentFile
        val composeFile = File(rootDir, "docker/docker-compose.yaml")
        val log: Logger = LoggerFactory.getLogger(AggregatorTest::class.java)

        @Container
        @JvmStatic
        val env: ComposeContainer = ComposeContainer(composeFile)
            .withServices(PUBSUB_SERVICE)
            .withExposedService(PUBSUB_SERVICE, PUBSUB_PORT)
            .withLocalCompose(true) // todo: fix it
            .withEnv("PORT", PUBSUB_PORT.toString())
            .waitingFor(PUBSUB_SERVICE, Wait.forListeningPort())
            .withLogConsumer(PUBSUB_SERVICE) {
                val line = it.utf8String.trimEnd()
                if (line.isNotEmpty() && !line.contains("channelRead")
                    && !line.contains("HTTP/2 connection")
                ) {
                    log.info("[DOCKER] $line")
                }
            }
    }

    @Test
    fun testParsesMessages() = runTest {
        val host = env.getServiceHost(PUBSUB_SERVICE, PUBSUB_PORT)
        val port = env.getServicePort(PUBSUB_SERVICE, PUBSUB_PORT)
        val emulatorHost = "$host:$port"
        val pubsubContext = PubSubContext(emulatorHost, PROJECT_ID)
        val requestTopic = TopicFactory(pubsubContext).use {
            it.create("status-topic")
            it.create("request-topic")
        }

        val statusSub = SubscriptionFactory(pubsubContext).use {
            it.create("request-topic", "request-sub")
            it.create("status-topic", "status-sub")
        }

        val aggregationContext = AggregationContext(
            projectId = PROJECT_ID,
            requestSubscriptionId = "request-sub",
            statusTopicId = "status-topic",
            userAgent = "AggregatorTest",
            port = 8080,
            emulatorHost = emulatorHost,
        )

        val topicName = TopicName.parse(requestTopic.name)
        val subName = SubscriptionName.parse(statusSub.name)
        val statusParser = AggregationStatus.parser()
        val aggregationJob = launch {
            AggregationProcess(aggregationContext).use { it.run() }
        }

        GcpSender<AggregationRequest>(topicName, "", emulatorHost).use {
            it.send(AggregationRequest.newBuilder().setRequestId("1").build())
            it.send(AggregationRequest.newBuilder().setRequestId("2").build())
            it.send(AggregationRequest.newBuilder().setRequestId("3").build())
        }

        GcpReceiver(subName, "", statusParser, emulatorHost).use { statusStream ->
            val statuses = statusStream.flow().map { it.ack(); it.msg }.take(3).toList()
            assert(statuses.size == 3)
            assert(statuses.map { it.requestId }.toSet() == setOf("1", "2", "3"))
        }

        aggregationJob.cancel()
        aggregationJob.join()
        pubsubContext.channel.shutdown() // todo: make better
        // todo: why test terminates too long?
    }
}