package org.jetbrains.ifed.executor.service

import org.jetbrains.ifed.common.std.awaitTermSignal
import org.jetbrains.ifed.common.std.requireEnv
import org.jetbrains.ifed.common.worker.TlsContext
import org.jetbrains.ifed.engine.factory.sandbox.server.SandboxServerEngineConfig
import org.jetbrains.ifed.engine.factory.sandbox.server.TaskEnvironmentFactoryImpl
import org.jetbrains.ifed.engine.pytorch.server.PipInstallPolicy
import org.jetbrains.ifed.engine.pytorch.server.PytorchServerRuntimeProbe
import org.jetbrains.ifed.engine.sandbox.isolation.api.IsolationConfig
import org.jetbrains.ifed.engine.sandbox.pool.WorkerPoolConfig
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.time.Duration

private val log = LoggerFactory.getLogger("org.jetbrains.ifed.executor.service.Main")

fun main() {
  val cpuCount = Runtime.getRuntime().availableProcessors()
  val venvDir = Path.of(requireEnv("IFED_PYTORCH_VENV_DIR"))

  val runtime = PytorchServerRuntimeProbe.probe(venvDir)
  val extraReadablePaths = buildList {
    add(runtime.basePrefix)
    addAll(runtime.extraReadablePaths)
  }

  val tmpDir = Path.of(System.getenv("IFED_WORK_DIR") ?: System.getProperty("java.io.tmpdir"))

  val envFactory = TaskEnvironmentFactoryImpl(
    baseVenvDir = venvDir,
    pipPolicy = PipInstallPolicy(
      indexUrl = System.getenv("IFED_PIP_INDEX_URL") ?: "https://pypi.org/simple/",
      extraAllowedHosts = System.getenv("IFED_PIP_EXTRA_ALLOWED_HOSTS")
        ?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList(),
      timeoutSecs = System.getenv("IFED_PIP_INSTALL_TIMEOUT_SECS")?.toLong() ?: 300L,
    ),
  )

  val ctx = ExecutorContext(
    temporalEndpoint = requireEnv("IFED_TEMPORAL_ENDPOINT"),
    port = requireEnv("PORT").toInt(),
    tls = TlsContext.fromEnv(),
    tmpDir = tmpDir,
    sandbox = SandboxServerEngineConfig(
      tffBatchSize = System.getenv("IFED_ENGINE_BATCH_SIZE")?.toInt() ?: 1,
      venvDir = venvDir.toString(),
      pool = WorkerPoolConfig(
        workerCount = System.getenv("IFED_SANDBOX_WORKER_COUNT")?.toInt() ?: (cpuCount * 2),
        idleTimeout = Duration.ofMinutes(10),
      ),
      isolation = IsolationConfig(
        memoryLimitMb = System.getenv("IFED_SANDBOX_MEMORY_LIMIT_MB")?.toInt() ?: 512,
        cpuLimit = System.getenv("IFED_SANDBOX_CPU_LIMIT")?.toInt() ?: cpuCount,
        pidsLimit = System.getenv("IFED_SANDBOX_PIDS_LIMIT")?.toInt() ?: 128,
        readablePaths = extraReadablePaths,
      ),
      extraEnv = mapOf(
        "IFED_LIBPYTHON_PATH" to runtime.libpython.toAbsolutePath().toString(),
        // Pass the probed home so the sandboxed worker never re-probes (it cannot
        // spawn python3 — posix_spawn is blocked by the worker's seccomp policy).
        "PYTHONHOME" to runtime.basePrefix.toAbsolutePath().toString(),
      ),
      envFactory = envFactory,
    ),
  )

  ExecutorService(ctx).use { starter ->
    starter.start()
    awaitTermSignal()
  }
}
