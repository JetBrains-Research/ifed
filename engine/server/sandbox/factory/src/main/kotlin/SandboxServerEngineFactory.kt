package org.jetbrains.ifed.engine.server.sandbox.factory

import SandboxWorkerPool
import SandboxWorkerPoolConfig
import SpawnedWorkerRuntimeFactory
import org.jetbrains.ifed.engine.api.ExecutionEngineType
import org.jetbrains.ifed.engine.server.api.ServerEngineFactory
import java.nio.file.Path

data class SandboxServerEngineConfig(
  val workDir: Path,
  val workerJarPath: Path,
  val poolConfig: SandboxWorkerPoolConfig,
)

class SandboxServerEngineFactory(config: SandboxServerEngineConfig) : ServerEngineFactory {
  private val runtimes = SpawnedWorkerRuntimeFactory(config.workDir, config.workerJarPath)
  private val workers = SandboxWorkerPool(config.poolConfig, runtimes)
  private val tffEngine = ServerEngineProxy(ExecutionEngineType.TFF, workers)
  private val kotlinEngine = ServerEngineProxy(ExecutionEngineType.KOTLIN, workers)
  override suspend fun start() {
    workers.start()
  }

  override fun create(type: ExecutionEngineType) = when (type) {
    ExecutionEngineType.TFF -> tffEngine
    ExecutionEngineType.KOTLIN -> kotlinEngine
    else -> throw IllegalArgumentException("Unknown execution engine type: $type")
  }

  override fun close() {
    workers.close()
  }
}
