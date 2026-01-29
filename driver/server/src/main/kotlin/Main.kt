package org.jetbrains.ifed.driver.service

import org.jetbrains.ifed.artifactStorage.factory.parseStorageFromEnv
import org.jetbrains.ifed.common.std.awaitTermSignal
import org.jetbrains.ifed.common.std.durationEnv
import org.jetbrains.ifed.common.std.requireEnv
import java.time.temporal.ChronoUnit

fun main() {

  val ctx = DriverContext(
    temporalEndpoint = requireEnv("TEMPORAL_ENDPOINT"),
    port = requireEnv("PORT").toInt(),
    tlsCertPath = System.getenv("TEMPORAL_TLS_CERT"),
    tlsKeyPath = System.getenv("TEMPORAL_TLS_KEY"),
    tlsCaPath = System.getenv("TEMPORAL_TLS_CA"),
    temporalUiUrl = System.getenv("TEMPORAL_UI_URL"),
    storage = parseStorageFromEnv() ?: throw IllegalArgumentException("Storage configuration is required"),
    accessTtl = durationEnv("ACCESS_REF_TTL_MINUTES", 15, ChronoUnit.MINUTES)
  )

  DriverService(ctx).use {
    it.start()
    awaitTermSignal()
  }
}
