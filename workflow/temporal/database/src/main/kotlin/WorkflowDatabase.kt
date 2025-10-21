package org.jetbrains.ifed.workflow.temporal.database

import org.slf4j.LoggerFactory
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.Network
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.images.builder.ImageFromDockerfile
import java.nio.file.Path
import java.time.Duration

fun createWorkflowDatabase(rootDir: Path, network: Network): GenericContainer<*> {
    val log = LoggerFactory.getLogger("WorkflowDatabase")
    val image = ImageFromDockerfile("ifed-workflow-database:local", false)
        .withDockerfile(rootDir.resolve("workflow/temporal/database/Dockerfile"))

    return GenericContainer(image)
        .waitingFor(Wait.forListeningPort())
        .withStartupTimeout(Duration.ofMinutes(3))
        .withNetwork(network)
        .withNetworkAliases("workflow-database")
        .withExposedPorts(8000)
        .withLogConsumer {
            val line = it.utf8String.trimEnd()
            if (line.isNotEmpty()) {
                log.info("[DOCKER] $line")
            }
        }
}