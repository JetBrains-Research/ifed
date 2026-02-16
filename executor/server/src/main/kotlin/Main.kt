package org.jetbrains.ifed.executor.service

import org.jetbrains.ifed.common.std.awaitTermSignal
import org.jetbrains.ifed.common.std.requireEnv
import org.jetbrains.ifed.common.worker.TlsContext
import org.jetbrains.ifed.engine.factory.inproc.server.InprocServerEngineConfig
import java.nio.file.Path

fun main() {
  val ctx = ExecutorContext(
    temporalEndpoint = requireEnv("TEMPORAL_ENDPOINT"),
    port = requireEnv("PORT").toInt(),
    tls = TlsContext.fromEnv(),
    tmpDir = Path.of(System.getenv("WORK_DIR") ?: System.getProperty("java.io.tmpdir")),
    engine = InprocServerEngineConfig(
      batchSize = System.getenv("ENGINE_BATCH_SIZE")?.toInt() ?: 1,
    )
  )

  ExecutorService(ctx).use { starter ->
    starter.start()
    awaitTermSignal()
  }
}
