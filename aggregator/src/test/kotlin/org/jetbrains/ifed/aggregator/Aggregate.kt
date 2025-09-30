package org.jetbrains.ifed.aggregator

// Kotlin
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.pubsub.gcp.init.PubSubContext
import org.jetbrains.ifed.pubsub.gcp.init.SubscriptionFactory
import org.jetbrains.ifed.pubsub.gcp.init.TopicFactory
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
            .withLocalCompose(true)
            .withEnv("PORT", PUBSUB_PORT.toString())
            .waitingFor(PUBSUB_SERVICE, Wait.forListeningPort())
            .withLogConsumer(PUBSUB_SERVICE) {
                val line = it.utf8String.trimEnd()
                if (line.isNotEmpty() && !line.contains("channelRead")
                    && !line.contains("Detected non-HTTP/2 connection")
                ) {
                    log.info("[DOCKER] $line")
                }
            }
    }

    @Test
    fun parsesMessages() = runTest {
        val host = env.getServiceHost(PUBSUB_SERVICE, PUBSUB_PORT)
        val port = env.getServicePort(PUBSUB_SERVICE, PUBSUB_PORT)
        val emulatorHost = "$host:$port"
        val pubsubContext = PubSubContext(emulatorHost, PROJECT_ID)
        TopicFactory(pubsubContext).use {
            it.create("request-topic")
            it.create("status-topic")
        }

        SubscriptionFactory(pubsubContext).use {
            it.create("request-topic", "request-sub")
        }

        // apply aggregator logic
        // check results
    }
}