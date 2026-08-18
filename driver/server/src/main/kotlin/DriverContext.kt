package org.jetbrains.ifed.driver.service

import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.common.worker.TlsContext
import org.slf4j.LoggerFactory
import java.time.Duration

data class DriverContext(
  val temporalEndpoint: String,
  val port: Int = 0,
  val tls: TlsContext = TlsContext(),
  val temporalUiUrl: String? = null,
  val metricsUiUrl: String? = null,
  val storage: ArtifactStorageSpec,
  // Cluster-internal: the executor is not routed externally, so the driver reads its
  // installed runtime on the client's behalf.
  val executorEndpoint: String,
  val accessTtl: Duration = Duration.ofMinutes(15),
) {
  init {
    LoggerFactory.getLogger(DriverContext::class.java).info("Initializing...")
  }
}
