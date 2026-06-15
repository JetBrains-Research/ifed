package org.jetbrains.ifed.artifactStorage.gcp.server

import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.artifactStorage.gcp.client.GcsStorageProvider
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.images.builder.ImageFromDockerfile
import java.net.ServerSocket
import java.nio.file.Path
import java.time.Duration

class StorageEmulator(val projectId: String, val bucketName: String, rootDir: Path) : GenericContainer<StorageEmulator>(
  ImageFromDockerfile("ifed-storage-server:local", false)
    .withDockerfile(rootDir.resolve("artifactStorage/gcp/server/Dockerfile"))
) {
  companion object {
    val log: Logger = LoggerFactory.getLogger(StorageEmulator::class.java)

    private fun findAvailablePort(): Int {
      return ServerSocket(0).use { it.localPort }
    }
  }

  private val containerPort: Int = 8000
  private val hostPort: Int = findAvailablePort()
  val endpoint: String = "http://localhost:$hostPort"

  init {
    addFixedExposedPort(hostPort, containerPort)
    withEnv("PORT", containerPort.toString())
    withEnv("IFED_PROJECT_ID", projectId)
    withEnv("IFED_BUCKET_NAME", bucketName)
    withEnv("IFED_EXTERNAL_URL", endpoint)
    waitingFor(Wait.forLogMessage(".*Ready to serve!.*", 1))
    withStartupTimeout(Duration.ofMinutes(3))
    withLogConsumer {
      val line = it.utf8String.trimEnd()
      log.debug("[DOCKER] $line")
    }

    GcsStorageProvider.register()
  }

  fun storage(prefix: String = "") = createArtifactStorage(
    ArtifactStorageSpec.Gcs(
      projectId = projectId,
      endpoint = endpoint,
      bucketName = bucketName,
      prefix = prefix,
    )
  )
}
