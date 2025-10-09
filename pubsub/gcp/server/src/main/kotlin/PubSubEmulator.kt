package org.jetbrains.pubsub.gcp.server

import com.google.protobuf.MessageLite
import com.google.protobuf.Parser
import org.jetbrains.ifed.pubsub.gcp.GcpChannel
import org.jetbrains.ifed.pubsub.gcp.GcpReceiver
import org.jetbrains.ifed.pubsub.gcp.GcpSender
import org.jetbrains.ifed.pubsub.gcp.init.PubSubContext
import org.jetbrains.ifed.pubsub.gcp.init.SubscriptionFactory
import org.jetbrains.ifed.pubsub.gcp.init.TopicFactory
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.images.builder.ImageFromDockerfile
import org.testcontainers.lifecycle.Startable
import java.nio.file.Path
import java.time.Duration

// pass which topics and subscriptions to create
class PubSubEmulator(
    port: Int,
    rootDir: Path,
    private val projectId: String,
) : Startable {
    companion object {
        val log: Logger = LoggerFactory.getLogger(PubSubEmulator::class.java)
        const val USER_AGENT = "test-agent"
    }

    val endpoint: String by lazy { "${container.host}:${container.firstMappedPort}" }

    fun <T : MessageLite> topicIn(name: String): GcpSender<T> {
        if (!topics.contains(name)) {
            TopicFactory(context).use { it.create(name) }
            SubscriptionFactory(context).use { it.create(name, name) }
            topics.add(name)
        }

        return GcpSender(projectId, name, USER_AGENT, channel)
    }

    fun <T : MessageLite> topicOut(name: String, parser: Parser<T>): GcpReceiver<T> {
        if (!topics.contains(name)) {
            TopicFactory(context).use { it.create(name) }
            SubscriptionFactory(context).use { it.create(name, name) }
            topics.add(name)
        }

        return GcpReceiver(projectId, name, USER_AGENT, parser, channel, 1)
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

    private val image: ImageFromDockerfile = ImageFromDockerfile("ifed-pubsub-server")
        .withDockerfile(rootDir.resolve("pubsub/gcp/server/Dockerfile"))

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

    private val topics = mutableSetOf<String>()
    private val channel: GcpChannel by lazy { GcpChannel(endpoint) }
    private val context: PubSubContext by lazy { PubSubContext(channel, projectId) }
}