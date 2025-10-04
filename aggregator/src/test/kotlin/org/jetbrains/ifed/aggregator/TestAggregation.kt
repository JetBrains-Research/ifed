package org.jetbrains.ifed.aggregator

import com.google.pubsub.v1.SubscriptionName
import com.google.pubsub.v1.TopicName
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.jetbrains.aggregator.api.*
import org.jetbrains.ifed.pubsub.gcp.GcpReceiver
import org.jetbrains.ifed.pubsub.gcp.GcpSender
import org.jetbrains.ifed.pubsub.gcp.init.PubSubContext
import org.jetbrains.ifed.pubsub.gcp.init.SubscriptionFactory
import org.jetbrains.ifed.pubsub.gcp.init.TopicFactory
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.File

//@Testcontainers
class AggregatorTest {
    companion object {
        const val PROJECT_ID = "test-project"
        const val REQUEST_TOPIC = "request-topic"
        const val REQUEST_SUB = "request-sub"
        const val STATUS_TOPIC = "status-topic"
        const val STATUS_SUB = "status-sub"

        val projectDir = requireNotNull(System.getProperty("projectDir"))
        val rootDir: File = File(projectDir).parentFile
    }

    private lateinit var pubsub: PubSubEmulator

    val aggregationContext by lazy {
        AggregationContext(
            projectId = PROJECT_ID,
            requestSubId = REQUEST_SUB,
            statusTopicId = STATUS_TOPIC,
            userAgent = "AggregatorTest",
            port = 8080,
            pubsubEndpoint = pubsub.channel.endpoint
        )
    }

    @BeforeEach
    fun setUp() {
        pubsub = PubSubEmulator(60000)
        val psCtx = PubSubContext(pubsub.channel, PROJECT_ID)
        TopicFactory(psCtx).use {
            it.create(STATUS_TOPIC)
            it.create(REQUEST_TOPIC)
        }

        SubscriptionFactory(psCtx).use {
            it.create(REQUEST_TOPIC, REQUEST_SUB)
            it.create(STATUS_TOPIC, STATUS_SUB)
        }
    }

    @AfterEach
    fun tearDown() {
        pubsub.close()
    }

    fun jsonRequest(id: String, p: String, cps: List<String>) = aggregationRequest {
        requestId = id
        plan = location {
            root = locationRoot {
                inplace = LocationRoot.InPlace.getDefaultInstance()
            }
            target = p
        }
        checkpoints = locationGroup {
            root = locationRoot {
                inplace = LocationRoot.InPlace.getDefaultInstance()
            }
            target += cps
        }
        engine = aggregationEngine {
            type = AggregationEngine.Type.JSON
        }
    }

    fun requestTopic() = GcpSender<AggregationRequest>(
        TopicName.of(PROJECT_ID, REQUEST_TOPIC),
        "test-agent",
        pubsub.channel
    )

    fun statusTopic() = GcpReceiver(
        SubscriptionName.of(PROJECT_ID, STATUS_SUB),
        "test-agent",
        AggregationStatus.parser(),
        pubsub.channel,
        1
    )
    
    // todo: perform real tf aggregation
    @Test
    fun testParsesMessages() = runTest {
        val aggregation = launch { AggregationProcess(aggregationContext).use { it.run() } }
        val requestTopic = requestTopic()
        val statusTopic = statusTopic()
        try {
            requestTopic.send(jsonRequest("1", """{"agg": "sum"}""", listOf("1", "2", "3")))
            val statuses = statusTopic.flow().map { it.ack(); it.msg }.take(1).toList()
            assert(statuses.size == 1)
            val status = statuses.first()
            assert(status.requestId == "1")
            assert(status.success.aggregatedCheckpoint.target == "6")
        } finally {
            requestTopic.close()
            statusTopic.close()
            aggregation.cancelAndJoin()
        }
    }
}