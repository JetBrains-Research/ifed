package org.jetbrains.ifed.meter.service

import org.jetbrains.ifed.common.std.awaitTermSignal
import org.jetbrains.ifed.common.std.requireEnv
import org.jetbrains.ifed.common.worker.TlsContext
import java.nio.file.Path

fun main() {
  val tmpDir = Path.of(System.getenv("IFED_WORK_DIR") ?: System.getProperty("java.io.tmpdir"))

  val ctx = MeterContext(
    temporalEndpoint = requireEnv("IFED_TEMPORAL_ENDPOINT"),
    port = requireEnv("PORT").toInt(),
    tls = TlsContext.fromEnv(),
    tmpDir = tmpDir,
    trackioConfig = MeterContext.trackioConfigFromEnv(),
    venvDir = System.getenv("IFED_METER_VENV_DIR"),
  )

  MeterService(ctx).use { starter ->
    starter.start()
    awaitTermSignal()
  }
}
