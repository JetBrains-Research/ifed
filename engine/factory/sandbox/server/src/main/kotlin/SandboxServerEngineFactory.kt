package org.jetbrains.ifed.engine.factory.sandbox.server

import org.jetbrains.ifed.engine.sandbox.pool.SubProcessWorkerRuntimeConfig
import org.jetbrains.ifed.engine.sandbox.pool.SubProcessWorkerRuntimeFactory
import org.jetbrains.ifed.engine.sandbox.pool.WorkerPaths
import org.jetbrains.ifed.engine.sandbox.pool.WorkerPool
import org.jetbrains.ifed.engine.sandbox.pool.WorkerPoolConfig
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.engine.api.server.ServerEngineFactory
import org.jetbrains.ifed.engine.sandbox.server.proxy.ServerEngineProxy

data class SandboxServerEngineConfig(
  val runtime: SubProcessWorkerRuntimeConfig,
  val pool: WorkerPoolConfig,
)

class SandboxServerEngineFactory(config: SandboxServerEngineConfig) : ServerEngineFactory {
  internal val dirs = WorkerPaths(config.runtime.baseDir)
  private val runtimes = SubProcessWorkerRuntimeFactory(config.runtime, dirs)
  private val workers = WorkerPool(config.pool, runtimes, dirs)
  override suspend fun start() {
    dirs.setup()
    workers.start()
  }

  override fun create(type: ExecutionEngineType) = when (type) {
    ExecutionEngineType.TFF -> ServerEngineProxy(ExecutionEngineType.TFF, workers)
    ExecutionEngineType.KOTLIN -> ServerEngineProxy(ExecutionEngineType.KOTLIN, workers)
    else -> throw IllegalArgumentException("Unknown execution engine type: $type")
  }

  override fun close() {
    workers.close()
    dirs.cleanup()
  }
}
