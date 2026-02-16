package org.jetbrains.ifed.engine.factory.sandbox.server

import SubProcessWorkerRuntimeConfig
import SubProcessWorkerRuntimeFactory
import WorkerPaths
import WorkerPool
import WorkerPoolConfig
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.engine.api.server.ServerEngineFactory
import org.jetbrains.ifed.engine.sandbox.server.proxy.ServerEngineProxy

data class SandboxServerEngineConfig(
  val runtime: SubProcessWorkerRuntimeConfig,
  val pool: WorkerPoolConfig,
)

class SandboxServerEngineFactory(config: SandboxServerEngineConfig) : ServerEngineFactory {
  private val dirs = WorkerPaths(config.runtime.baseDir)
  private val runtimes = SubProcessWorkerRuntimeFactory(config.runtime, dirs)
  private val workers = WorkerPool(config.pool, runtimes, dirs)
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
