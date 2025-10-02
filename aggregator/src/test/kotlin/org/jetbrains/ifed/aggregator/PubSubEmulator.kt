package org.jetbrains.ifed.aggregator

import org.jetbrains.ifed.aggregator.AggregatorTest.Companion.rootDir
import org.jetbrains.org.jetbrains.ifed.pubsub.gcp.GcpChannel
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.images.builder.ImageFromDockerfile
import java.time.Duration

class PubSubEmulator(port: Int) : AutoCloseable {
    companion object {
        val log: Logger = LoggerFactory.getLogger(PubSubEmulator::class.java)
    }

    private val image: ImageFromDockerfile = ImageFromDockerfile("ifed-pubsub-broker")
        .withDockerfile(rootDir.resolve("docker/pubsub/broker/Dockerfile").toPath())

    private val container = GenericContainer(image)
        .withEnv("PORT", port.toString())
        .withExposedPorts(port)
        .waitingFor(Wait.forListeningPort())
        .withStartupTimeout(Duration.ofMinutes(3))
        .withLogConsumer {
            val line = it.utf8String.trimEnd()
            if (line.isNotEmpty() && !line.contains("channelRead")
                && !line.contains("HTTP/2 connection")
            ) {
                log.info("[DOCKER] $line")
            }
        }

    init {
        container.start()
    }

    val channel: GcpChannel by lazy {
        GcpChannel("${container.host}:${container.firstMappedPort}")
    }

    override fun close() {
        channel.close()
        val name = container.containerName
        try {
            log.debug("Stopping container for $name")
            container.stop()
            log.debug("Container stopped for $name")
        } catch (t: Throwable) {
            log.error("Error stopping container for $name: $t")
        }
    }
}