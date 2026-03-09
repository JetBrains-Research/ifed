package org.jetbrains.ifed.executor.service

import org.jetbrains.ifed.common.std.awaitTermSignal
import org.jetbrains.ifed.common.std.requireEnv
import org.jetbrains.ifed.common.worker.TlsContext
import org.jetbrains.ifed.engine.factory.sandbox.server.SandboxServerEngineConfig
import org.jetbrains.ifed.engine.sandbox.isolation.api.IsolationConfig
import org.jetbrains.ifed.engine.sandbox.pool.WorkerPoolConfig
import java.nio.file.Path
import java.time.Duration

fun main() {
  val cpuCount = Runtime.getRuntime().availableProcessors()
  val ctx = ExecutorContext(
    temporalEndpoint = requireEnv("TEMPORAL_ENDPOINT"),
    port = requireEnv("PORT").toInt(),
    tls = TlsContext.fromEnv(),
    tmpDir = Path.of(System.getenv("WORK_DIR") ?: System.getProperty("java.io.tmpdir")),
    sandbox = SandboxServerEngineConfig(
      tffBatchSize = System.getenv("ENGINE_BATCH_SIZE")?.toInt() ?: 1,
      venvDir = System.getenv("PYTORCH_VENV_DIR"),
      pool = WorkerPoolConfig(
        workerCount = System.getenv("SANDBOX_WORKER_COUNT")?.toInt() ?: (cpuCount * 2),
        idleTimeout = Duration.ofMinutes(10),
      ),
      isolation = IsolationConfig(
        memoryLimitMb = System.getenv("SANDBOX_MEMORY_LIMIT_MB")?.toInt() ?: 512,
        cpuLimit = System.getenv("SANDBOX_CPU_LIMIT")?.toInt() ?: cpuCount,
        pidsLimit = System.getenv("SANDBOX_PIDS_LIMIT")?.toInt() ?: 128,
      ),
    ),
  )

  ExecutorService(ctx).use { starter ->
    starter.start()
    awaitTermSignal()
  }
}
