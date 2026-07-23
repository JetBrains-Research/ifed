package org.jetbrains.ifed.driver.service

import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.common.worker.TlsContext
import org.slf4j.LoggerFactory
import java.time.Duration

data class DriverContext(
  val temporalEndpoint: String,
  val requirePrincipal: Boolean,
  val port: Int = 0,
  val tls: TlsContext = TlsContext(),
  val temporalUiUrl: String? = null,
  val metricsUiUrl: String? = null,
  val storage: ArtifactStorageSpec,
  val accessTtl: Duration = Duration.ofMinutes(15),
  val workDir: String,
) {
  init {
    LoggerFactory.getLogger(DriverContext::class.java).info("Initializing...")
  }
}
