package org.jetbrains.ifed.workflow.temporal.server

import org.jetbrains.ifed.common.readEnvFile
import org.jetbrains.ifed.workflow.temporal.database.WorkflowDatabase
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.Network
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.images.builder.ImageFromDockerfile
import org.testcontainers.lifecycle.Startable
import java.nio.file.Path
import java.time.Duration

class WorkflowServer(rootDir: Path) : Startable {
    companion object {
        val log: Logger = LoggerFactory.getLogger(WorkflowServer::class.java)
        val network: Network = Network.newNetwork()
    }

    val endpoint by lazy { "${container.host}:${container.firstMappedPort}" }
    val database = WorkflowDatabase(rootDir, network)

    override fun start() {
        log.debug("Starting container for workflow database")
        database.start()
        container
            .withEnv("POSTGRES_SEEDS", database.host)
            .withEnv("VISIBILITY_POSTGRES_SEEDS", database.host)
        log.debug("Starting container for workflow server")
        container.start()
        log.debug("Container for workflow database started")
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

        database.stop()
    }

    private val image = ImageFromDockerfile("ifed-workflow-server:local", false)
        .withDockerfile(rootDir.resolve("workflow/temporal/server/Dockerfile"))

    private val container = GenericContainer(image)
        .waitingFor(Wait.forListeningPort())
        .withStartupTimeout(Duration.ofMinutes(3))
        .withEnv(readEnvFile(rootDir.resolve("workflow/temporal/server/config.dev.env")))
        .withExposedPorts(8000)
        .withNetwork(network)
        .withLogConsumer {
            val line = it.utf8String.trimEnd()
            if (line.isNotEmpty()) {
                WorkflowDatabase.Companion.log.info("[DOCKER] $line")
            }
        }
}