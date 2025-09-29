package org.jetbrains.ifed.aggregator

// Kotlin
import org.junit.jupiter.api.Test
import org.testcontainers.containers.DockerComposeContainer
import java.io.File

class ComposeTest {
    val pubsubSvc = "pubsub-broker"
    val pubsubPort = 60000
    @Test
    fun upCompose() {
        val projectDir = requireNotNull(System.getProperty("projectDir"))
        val composeFile = File(projectDir, "docker/docker-compose.yaml")
        val env = DockerComposeContainer(composeFile)
            .withServices(pubsubSvc)
            .withExposedService(pubsubSvc, pubsubPort)
            .withEnv("TOPIC_...", "test-in") // todo: change

        env.start()
        val host = env.getServiceHost(pubsubSvc, pubsubPort)
        val port = env.getServicePort(pubsubSvc, pubsubPort)

        // create topics via gcp.init
        // apply aggregator logic
        // check results

        env.stop()
    }
}