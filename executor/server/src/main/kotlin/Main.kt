package org.jetbrains.ifed.executor.service

import org.jetbrains.ifed.common.std.awaitTermSignal
import org.jetbrains.ifed.common.std.requireEnv
import org.jetbrains.ifed.common.worker.TlsContext
import org.jetbrains.ifed.executor.core.ServerEngineContext
import java.nio.file.Path

fun main() {
  val ctx = ExecutorContext(
    temporalEndpoint = requireEnv("TEMPORAL_ENDPOINT"),
    port = requireEnv("PORT").toInt(),
    tls = TlsContext.fromEnv(),
    engine = ServerEngineContext(
      batchSize = System.getenv("ENGINE_BATCH_SIZE")?.toInt() ?: 1,
      tmpDir = Path.of(System.getenv("WORK_DIR") ?: System.getProperty("java.io.tmpdir"))
    )
  )

  ExecutorService(ctx).use { starter ->
    starter.start()
    awaitTermSignal()
  }
}
