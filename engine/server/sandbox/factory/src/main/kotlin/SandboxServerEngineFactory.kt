package org.jetbrains.ifed.engine.server.sandbox.factory

import SandboxWorkerPool
import SandboxWorkerPoolConfig
import org.jetbrains.ifed.engine.api.ExecutionEngineType
import org.jetbrains.ifed.engine.server.api.ServerEngineFactory

class SandboxServerEngineFactory(config: SandboxWorkerPoolConfig) : ServerEngineFactory {
  private val workers = SandboxWorkerPool(config)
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
