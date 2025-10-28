package org.jetbrains.ifed.pubsub.gcp.server

import org.jetbrains.ifed.artifactStorage.api.ArtifactStorage
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.gcp.client.GcsBucket
import org.jetbrains.ifed.artifactStorage.gcp.init.BucketFactory
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.images.builder.ImageFromDockerfile
import java.nio.file.Path
import java.time.Duration

class StorageEmulator(
    private val projectId: String,
    rootDir: Path,
) : GenericContainer<StorageEmulator>(
    ImageFromDockerfile("ifed-storage-server:local", false)
        .withDockerfile(rootDir.resolve("objectStorage/gcp/server/Dockerfile"))
) {
    companion object {
        val log: Logger = LoggerFactory.getLogger(StorageEmulator::class.java)
    }

    private val port: Int = 8000
    val endpoint: String by lazy {
        "http://$host:${getMappedPort(port)}"
    }

    private val buckerFactory: BucketFactory by lazy { BucketFactory(projectId, endpoint) }

    init {
        withEnv("PORT", port.toString())
        withExposedPorts(port)
        waitingFor(Wait.forListeningPort())
        withStartupTimeout(Duration.ofMinutes(3))
        withLogConsumer {
            val line = it.utf8String.trimEnd()
            log.info("[DOCKER] $line")
        }
    }

    fun createBucket(name: String, prefix: String): ArtifactStorage {
        buckerFactory.create(name)
        return GcsBucket(
            ArtifactStorageSpec.Gcs(
                projectId = projectId,
                emulatorEndpoint = endpoint,
                bucketName = name,
                prefix = prefix
            )
        )
    }
}