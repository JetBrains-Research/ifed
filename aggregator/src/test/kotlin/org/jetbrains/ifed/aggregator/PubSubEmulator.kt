package org.jetbrains.ifed.aggregator

import org.jetbrains.ifed.aggregator.AggregatorTest.Companion.rootDir
import org.jetbrains.ifed.pubsub.gcp.GcpChannel
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.images.builder.ImageFromDockerfile
import org.testcontainers.lifecycle.Startable
import java.time.Duration

// pass which topics and subscriptions to create
class PubSubEmulator(port: Int) : Startable {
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

    val channel: GcpChannel by lazy {
        GcpChannel("${container.host}:${container.firstMappedPort}")
    }

    override fun start() {
        container.start()
    }

    override fun stop() {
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