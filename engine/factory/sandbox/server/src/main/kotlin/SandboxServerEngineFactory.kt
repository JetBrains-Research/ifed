package org.jetbrains.ifed.engine.factory.sandbox.server

import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.engine.api.server.NoopTaskEnvironmentFactory
import org.jetbrains.ifed.engine.api.server.ServerEngine
import org.jetbrains.ifed.engine.api.server.ServerEngineFactory
import org.jetbrains.ifed.engine.api.server.TaskEnvironmentFactory
import org.jetbrains.ifed.engine.sandbox.common.OsPlatform
import org.jetbrains.ifed.engine.sandbox.isolation.api.IsolationConfig
import org.jetbrains.ifed.engine.sandbox.isolation.api.ProcessIsolationFactory
import org.jetbrains.ifed.engine.sandbox.isolation.linux.LinuxProcessIsolationFactory
import org.jetbrains.ifed.engine.sandbox.isolation.macos.MacOsProcessIsolationFactory
import org.jetbrains.ifed.engine.sandbox.pool.ProcessWorkerRuntimeConfig
import org.jetbrains.ifed.engine.sandbox.pool.ProcessWorkerRuntimeFactory
import org.jetbrains.ifed.engine.sandbox.pool.WorkerPool
import org.jetbrains.ifed.engine.sandbox.pool.WorkerPoolConfig
import org.jetbrains.ifed.engine.sandbox.server.proxy.ServerEngineProxy
import java.nio.file.Path

data class SandboxServerEngineConfig(
  val tffBatchSize: Int = 1,
  val venvDir: String? = null,
  val pool: WorkerPoolConfig,
  val isolation: IsolationConfig,
  val extraEnv: Map<String, String> = emptyMap(),
  val envFactory: TaskEnvironmentFactory,
)

class SandboxServerEngineFactory(config: SandboxServerEngineConfig) : ServerEngineFactory {
  private val envFactory = config.envFactory
  private val isolationConfig = buildList {
    addAll(config.isolation.readablePaths)
    config.venvDir?.let { add(Path.of(it)) }
  }.let { config.isolation.copy(readablePaths = it) }
  private val isolationFactory: ProcessIsolationFactory = when (OsPlatform.current) {
    OsPlatform.MAC_OS -> MacOsProcessIsolationFactory(isolationConfig)
    OsPlatform.LINUX -> LinuxProcessIsolationFactory(isolationConfig)
    else -> throw IllegalStateException("Unsupported OS: ${OsPlatform.current}")
  }
  private val runtimes = ProcessWorkerRuntimeFactory(
    config = ProcessWorkerRuntimeConfig(
      extraArgs = buildList {
        add("--tff-batch-size"); add(config.tffBatchSize.toString())
        config.venvDir?.let { add("--venv-dir"); add(it) }
      },
      extraEnv = config.extraEnv,
    ),
    isolationFactory = isolationFactory,
    workerJarResourcePath = "/embedded/server-worker.jar",
  )
  private val workers = WorkerPool(config.pool, runtimes)

  override suspend fun start() {
    workers.start()
  }

  private val supportedTypes = setOf(
    ExecutionEngineType.TFF, ExecutionEngineType.KOTLIN, ExecutionEngineType.PYTORCH,
  )

  override fun create(type: ExecutionEngineType): ServerEngine {
    require(type in supportedTypes) { "Unsupported engine type: $type" }
    return ServerEngineProxy(type, workers, envFactory)
  }

  override fun close() {
    workers.close()
    isolationFactory.close()
  }
}
