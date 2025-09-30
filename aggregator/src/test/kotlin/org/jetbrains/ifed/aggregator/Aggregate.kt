package org.jetbrains.ifed.aggregator

// Kotlin
import org.junit.jupiter.api.Test
import org.testcontainers.containers.DockerComposeContainer
import kotlinx.coroutines.test.runTest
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
        val projectDir = requireNotNull(System.getProperty("projectDir"))
        val rootDir: File = File(projectDir).parentFile
        val composeFile = File(rootDir, "docker/docker-compose.yaml")
        val log = LoggerFactory.getLogger(AggregatorTest::class.java)
        @Container
        @JvmStatic
        val env: ComposeContainer = ComposeContainer(composeFile)
            .withServices(PUBSUB_SERVICE)
            .withExposedService(PUBSUB_SERVICE, PUBSUB_PORT)
            .withLocalCompose(true)
            .withEnv("PORT", PUBSUB_PORT.toString())
            .waitingFor(PUBSUB_SERVICE, Wait.forListeningPort())
            .withLogConsumer(PUBSUB_SERVICE) { log.info("[DOCKER] ${it.utf8String.trimEnd()}") }
    }

    @Test
    fun parsesMessages() = runTest {
        //env.start()

        val host = env.getServiceHost(PUBSUB_SERVICE, PUBSUB_PORT)
        val port = env.getServicePort(PUBSUB_SERVICE, PUBSUB_PORT)
        println("Host: $host, port: $port")
        // create topics via gcp.init
        // apply aggregator logic
        // check results

        //env.stop()
    }
}