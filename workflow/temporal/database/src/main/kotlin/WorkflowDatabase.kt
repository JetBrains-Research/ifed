package org.jetbrains.ifed.workflow.temporal.database

import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.Network
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.images.builder.ImageFromDockerfile
import org.testcontainers.lifecycle.Startable
import java.nio.file.Path
import java.time.Duration

class WorkflowDatabase(rootDir: Path, network: Network) : Startable {
    companion object {
        val log: Logger = LoggerFactory.getLogger(WorkflowDatabase::class.java)
    }

    val port: String by lazy { container.firstMappedPort.toString() }
    val host: String by lazy { container.containerName.removePrefix("/") }

    override fun start() {
        container.start()
    }

    override fun stop() {
        val name = container.containerName
        try {
            log.debug("Stopping container for $name")
            container.stop()
            log.debug("Container stopped for $name")
        } catch (t: Throwable) {
            log.error("Error stopping container for $name: $t")
        }
    }

    private val image = ImageFromDockerfile("ifed-workflow-database:local", false)
        .withDockerfile(rootDir.resolve("workflow/temporal/database/Dockerfile"))

    private val container = GenericContainer(image)
        .waitingFor(Wait.forListeningPort())
        .withStartupTimeout(Duration.ofMinutes(3))
        .withNetwork(network)
        .withExposedPorts(8000)
        .withLogConsumer {
            val line = it.utf8String.trimEnd()
            if (line.isNotEmpty()) {
                log.info("[DOCKER] $line")
            }
        }
}