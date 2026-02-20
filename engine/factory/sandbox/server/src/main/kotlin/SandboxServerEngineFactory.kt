package org.jetbrains.ifed.engine.factory.sandbox.server

import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.engine.api.server.ServerEngineFactory
import org.jetbrains.ifed.engine.sandbox.isolation.api.IsolationConfig
import org.jetbrains.ifed.engine.sandbox.isolation.factory.createProcessIsolationFactory
import org.jetbrains.ifed.engine.sandbox.pool.ProcessWorkerRuntimeConfig
import org.jetbrains.ifed.engine.sandbox.pool.ProcessWorkerRuntimeFactory
import org.jetbrains.ifed.engine.sandbox.pool.WorkerPool
import org.jetbrains.ifed.engine.sandbox.pool.WorkerPoolConfig
import org.jetbrains.ifed.engine.sandbox.server.proxy.ServerEngineProxy

data class SandboxServerEngineConfig(
  val tffBatchSize: Int = 1,
  val pool: WorkerPoolConfig,
  val isolation: IsolationConfig,
)

class SandboxServerEngineFactory(config: SandboxServerEngineConfig) : ServerEngineFactory {
  private val isolationFactory = createProcessIsolationFactory(config.isolation)
  private val runtimes = ProcessWorkerRuntimeFactory(
    config = ProcessWorkerRuntimeConfig(
      extraArgs = listOf("--tff-batch-size", config.tffBatchSize.toString()),
    ),
    isolationFactory = isolationFactory,
    workerJarResourcePath = "/embedded/server-worker.jar",
  )
  private val workers = WorkerPool(config.pool, runtimes)

  override suspend fun start() {
    workers.start()
  }

  override fun create(type: ExecutionEngineType) = when (type) {
    ExecutionEngineType.TFF -> ServerEngineProxy(ExecutionEngineType.TFF, workers)
    ExecutionEngineType.KOTLIN -> ServerEngineProxy(ExecutionEngineType.KOTLIN, workers)
    else -> throw IllegalArgumentException("Unknown execution engine type: $type")
  }

  override fun close() {
    workers.close()
    isolationFactory.close()
  }
}
