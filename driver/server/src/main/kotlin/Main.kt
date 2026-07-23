package org.jetbrains.ifed.driver.service

import org.jetbrains.ifed.artifactStorage.factory.parseStorageFromEnv
import org.jetbrains.ifed.common.std.awaitTermSignal
import org.jetbrains.ifed.common.std.durationEnv
import org.jetbrains.ifed.common.std.requireEnv
import org.jetbrains.ifed.common.worker.TlsContext
import java.time.temporal.ChronoUnit

fun main() {
  val ctx = DriverContext(
    temporalEndpoint = requireEnv("IFED_TEMPORAL_ENDPOINT"),
    requirePrincipal = System.getenv("IFED_DRIVER_REQUIRE_PRINCIPAL")?.toBoolean() ?: false,
    port = requireEnv("PORT").toInt(),
    tls = TlsContext.fromEnv(),
    temporalUiUrl = System.getenv("IFED_TEMPORAL_UI_URL"),
    metricsUiUrl = System.getenv("IFED_TRACKIO_UI_URL"),
    storage = parseStorageFromEnv() ?: throw IllegalArgumentException("Storage configuration is required"),
    accessTtl = durationEnv("IFED_ACCESS_REF_TTL_MINUTES", 15, ChronoUnit.MINUTES),
    workDir = System.getenv("IFED_WORK_DIR") ?: "",
  )

  DriverService(ctx).use {
    it.start()
    awaitTermSignal()
  }
}
