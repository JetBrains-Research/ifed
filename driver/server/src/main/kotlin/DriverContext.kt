package org.jetbrains.ifed.driver.service

import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.slf4j.LoggerFactory
import java.time.Duration

data class DriverContext(
  val temporalEndpoint: String,
  val port: Int = 0,
  val tlsCertPath: String? = null,
  val tlsKeyPath: String? = null,
  val tlsCaPath: String? = null,
  val temporalUiUrl: String? = null,
  val storage: ArtifactStorageSpec,
  val accessTtl: Duration = Duration.ofMinutes(15),
) {
  init {
    LoggerFactory.getLogger(DriverContext::class.java).info("Initializing...")
  }
}
