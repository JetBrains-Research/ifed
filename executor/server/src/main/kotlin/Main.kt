package org.jetbrains.ifed.executor.service

import org.jetbrains.ifed.common.std.awaitTermSignal
import org.jetbrains.ifed.common.std.requireEnv
import org.jetbrains.ifed.common.worker.TlsContext
import org.jetbrains.ifed.engine.api.server.NoopTaskEnvironmentFactory
import org.jetbrains.ifed.engine.api.server.TaskEnvironmentFactory
import org.jetbrains.ifed.engine.factory.sandbox.server.SandboxServerEngineConfig
import org.jetbrains.ifed.engine.pytorch.server.PipInstallPolicy
import org.jetbrains.ifed.engine.pytorch.server.PytorchServerRuntimeProbe
import org.jetbrains.ifed.engine.factory.sandbox.server.TaskEnvironmentFactoryImpl
import org.jetbrains.ifed.engine.sandbox.isolation.api.IsolationConfig
import org.jetbrains.ifed.engine.sandbox.pool.WorkerPoolConfig
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.time.Duration

private val log = LoggerFactory.getLogger("org.jetbrains.ifed.executor.service.Main")

fun main() {
  val cpuCount = Runtime.getRuntime().availableProcessors()
  val venvDir = System.getenv("PYTORCH_VENV_DIR")

  val extraReadablePaths = mutableListOf<Path>()
  val extraEnv = mutableMapOf<String, String>()
  if (venvDir != null) {
    try {
      val runtime = PytorchServerRuntimeProbe.probe(Path.of(venvDir))
      extraReadablePaths.add(runtime.basePrefix)
      extraReadablePaths.addAll(runtime.extraReadablePaths)
      extraEnv["IFED_LIBPYTHON_PATH"] = runtime.libpython.toAbsolutePath().toString()
    } catch (e: Exception) {
      log.warn("Failed to probe venv Python runtime ($venvDir); libpython will be resolved by fallback glob: ${e.message}")
    }
  }

  val tmpDir = Path.of(System.getenv("WORK_DIR") ?: System.getProperty("java.io.tmpdir"))

  val envFactory: TaskEnvironmentFactory = if (venvDir != null) {
    TaskEnvironmentFactoryImpl(
      baseVenvDir = Path.of(venvDir),
      pipPolicy = PipInstallPolicy(
        indexUrl = System.getenv("IFED_PIP_INDEX_URL") ?: "https://pypi.org/simple/",
        extraAllowedHosts = System.getenv("IFED_PIP_EXTRA_ALLOWED_HOSTS")
          ?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList(),
        timeoutSecs = System.getenv("IFED_PIP_INSTALL_TIMEOUT_SECS")?.toLong() ?: 300L,
      ),
    )
  } else NoopTaskEnvironmentFactory

  val ctx = ExecutorContext(
    temporalEndpoint = requireEnv("TEMPORAL_ENDPOINT"),
    port = requireEnv("PORT").toInt(),
    tls = TlsContext.fromEnv(),
    tmpDir = tmpDir,
    sandbox = SandboxServerEngineConfig(
      tffBatchSize = System.getenv("ENGINE_BATCH_SIZE")?.toInt() ?: 1,
      venvDir = venvDir,
      pool = WorkerPoolConfig(
        workerCount = System.getenv("SANDBOX_WORKER_COUNT")?.toInt() ?: (cpuCount * 2),
        idleTimeout = Duration.ofMinutes(10),
      ),
      isolation = IsolationConfig(
        memoryLimitMb = System.getenv("SANDBOX_MEMORY_LIMIT_MB")?.toInt() ?: 512,
        cpuLimit = System.getenv("SANDBOX_CPU_LIMIT")?.toInt() ?: cpuCount,
        pidsLimit = System.getenv("SANDBOX_PIDS_LIMIT")?.toInt() ?: 128,
        readablePaths = extraReadablePaths,
      ),
      extraEnv = extraEnv,
      envFactory = envFactory,
    ),
  )

  ExecutorService(ctx).use { starter ->
    starter.start()
    awaitTermSignal()
  }
}
