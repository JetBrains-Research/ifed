package org.jetbrains.ifed.pubsub.gcp.server

import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.images.builder.ImageFromDockerfile
import java.nio.file.Path
import java.time.Duration

class StorageEmulator(
    private val projectId: String,
    private val bucketName: String,
    rootDir: Path,
) : GenericContainer<StorageEmulator>(
    ImageFromDockerfile("ifed-storage-server:local", false)
        .withDockerfile(rootDir.resolve("artifactStorage/gcp/server/Dockerfile"))
) {
    companion object {
        val log: Logger = LoggerFactory.getLogger(StorageEmulator::class.java)
    }

    private val port: Int = 8000
    val endpoint: String by lazy {
        "http://$host:${getMappedPort(port)}"
    }

    init {
        withEnv("PORT", port.toString())
        withEnv("PROJECT_ID", projectId)
        withEnv("BUCKET_NAME", bucketName)
        withExposedPorts(port)
        waitingFor(Wait.forLogMessage(".*Ready to serve!.*", 1))
        withStartupTimeout(Duration.ofMinutes(3))
        withLogConsumer {
            val line = it.utf8String.trimEnd()
            log.info("[DOCKER] $line")
        }
    }
}