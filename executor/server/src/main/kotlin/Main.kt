package org.jetbrains.ifed.executor.service

import org.jetbrains.ifed.common.std.awaitTermSignal
import org.jetbrains.ifed.common.std.requireEnv
import org.jetbrains.ifed.common.worker.TlsContext
import java.nio.file.Path

fun main() {
  val ctx = ExecutorContext(
    temporalEndpoint = requireEnv("TEMPORAL_ENDPOINT"),
    port = requireEnv("PORT").toInt(),
    tls = TlsContext.fromEnv(),
    tmpDir = Path.of(System.getenv("WORK_DIR") ?: System.getProperty("java.io.tmpdir")),
    batchSize = System.getenv("ENGINE_BATCH_SIZE")?.toInt() ?: 1,
    workerCount = System.getenv("SANDBOX_WORKER_COUNT")?.toInt() ?: 1,
    memoryLimitMb = System.getenv("SANDBOX_MEMORY_LIMIT_MB")?.toInt() ?: 512,
    cpuLimit = System.getenv("SANDBOX_CPU_LIMIT")?.toInt() ?: 1,
  )

  ExecutorService(ctx).use { starter ->
    starter.start()
    awaitTermSignal()
  }
}
