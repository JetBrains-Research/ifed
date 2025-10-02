package org.jetbrains.ifed.aggregator

import com.google.pubsub.v1.SubscriptionName
import com.google.pubsub.v1.TopicName
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.jetbrains.aggregator.api.AggregationRequest
import org.jetbrains.aggregator.api.AggregationStatus
import org.jetbrains.ifed.pubsub.gcp.init.PubSubContext
import org.jetbrains.ifed.pubsub.gcp.init.SubscriptionFactory
import org.jetbrains.ifed.pubsub.gcp.init.TopicFactory
import org.jetbrains.org.jetbrains.ifed.pubsub.gcp.GcpEmulatorChannel
import org.jetbrains.org.jetbrains.ifed.pubsub.gcp.GcpReceiver
import org.jetbrains.org.jetbrains.ifed.pubsub.gcp.GcpSender
import org.junit.jupiter.api.Test
import java.io.File

//@Testcontainers
class AggregatorTest {
    companion object {
        const val PUBSUB_SERVICE = "pubsub-broker"

        //const val PUBSUB_PORT = 60000
        const val PROJECT_ID = "test-project"
        const val REQUEST_TOPIC = "request-topic"
        const val REQUEST_SUB = "request-sub"
        const val STATUS_TOPIC = "status-topic"
        const val STATUS_SUB = "status-sub"

        val projectDir = requireNotNull(System.getProperty("projectDir"))
        val rootDir: File = File(projectDir).parentFile
    }

    fun createTopicsAndSubscriptions(pubSubEndpoint: String) {
        GcpEmulatorChannel(pubSubEndpoint).use { channel ->
            val pubsubContext = PubSubContext(channel, PROJECT_ID)
            TopicFactory(pubsubContext).use {
                it.create("status-topic")
                it.create("request-topic")
            }

            SubscriptionFactory(pubsubContext).use {
                it.create("request-topic", "request-sub")
                it.create("status-topic", "status-sub")
            }
        }
    }

    fun TestScope.runAggregator(pubSubEndpoint: String) = launch {
        val ctx = AggregationContext(
            projectId = PROJECT_ID,
            requestSubscriptionId = REQUEST_SUB,
            statusTopicId = STATUS_TOPIC,
            userAgent = "AggregatorTest",
            port = 8080,
            emulatorHost = pubSubEndpoint,
        )

        AggregationProcess(ctx).use { it.run() }
    }

    // todo: perform fake aggregation
    // todo: perform real tf aggregation
    @Test
    fun testParsesMessages() = runTest {
        PubSubEmulator(60000).use { pubsub ->
            createTopicsAndSubscriptions(pubsub.endpoint)
            val aggregationJob = runAggregator(pubsub.endpoint)
            GcpEmulatorChannel(pubsub.endpoint).use { channel ->
                val topicName = TopicName.of(PROJECT_ID, REQUEST_TOPIC)
                GcpSender<AggregationRequest>(topicName, "", channel).use {
                    it.send(AggregationRequest.newBuilder().setRequestId("1").build())
                    it.send(AggregationRequest.newBuilder().setRequestId("2").build())
                    it.send(AggregationRequest.newBuilder().setRequestId("3").build())
                }

                val subName = SubscriptionName.of(PROJECT_ID, STATUS_SUB)
                val statusParser = AggregationStatus.parser()
                GcpReceiver(subName, "", statusParser, channel).use { statusStream ->
                    val statuses = statusStream.flow().map { it.ack(); it.msg }.take(3).toList()
                    assert(statuses.size == 3)
                    assert(statuses.map { it.requestId }.toSet() == setOf("1", "2", "3"))
                }
            }

            aggregationJob.cancel()
            aggregationJob.join()
        }
    }
}