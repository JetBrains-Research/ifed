package org.jetbrains.ifed.temporal.database

import org.slf4j.LoggerFactory
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.Network
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.images.builder.ImageFromDockerfile
import java.nio.file.Path
import java.time.Duration

fun createTemporalDatabase(rootDir: Path, network: Network): GenericContainer<*> {
    val log = LoggerFactory.getLogger("TemporalDatabase")
    val image = ImageFromDockerfile("ifed-temporal-database:local", false)
        .withDockerfile(rootDir.resolve("temporal/database/Dockerfile"))

    return GenericContainer(image)
        .waitingFor(Wait.forListeningPort())
        .withStartupTimeout(Duration.ofMinutes(3))
        .withNetwork(network)
        .withNetworkAliases("temporal-database")
        .withExposedPorts(8000)
        .withLogConsumer {
            val line = it.utf8String.trimEnd()
            if (line.isNotEmpty()) {
                log.info("[DOCKER] $line")
            }
        }
}