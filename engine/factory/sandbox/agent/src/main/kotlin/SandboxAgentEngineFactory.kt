package org.jetbrains.ifed.engine.factory.sandbox.agent

import org.jetbrains.ifed.engine.api.agent.AgentEngine
import org.jetbrains.ifed.engine.api.agent.AgentEngineFactory
import org.jetbrains.ifed.engine.api.agent.DatasetGetter
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.engine.sandbox.agent.proxy.AgentEngineProxy
import org.jetbrains.ifed.engine.sandbox.isolation.api.IsolationConfig
import org.jetbrains.ifed.engine.sandbox.isolation.factory.createProcessIsolationFactory
import org.jetbrains.ifed.engine.sandbox.pool.ProcessWorkerRuntimeFactory
import org.jetbrains.ifed.engine.sandbox.pool.SubProcessWorkerRuntimeConfig
import org.jetbrains.ifed.engine.sandbox.pool.WorkerPool
import org.jetbrains.ifed.engine.sandbox.pool.WorkerPoolConfig

data class SandboxAgentEngineConfig(
  val datasetDir: String,
  val pool: WorkerPoolConfig,
  val isolation: IsolationConfig,
)

class SandboxAgentEngineFactory(config: SandboxAgentEngineConfig) : AgentEngineFactory {
  private val isolationFactory = createProcessIsolationFactory(config.isolation)
  private val runtimes = ProcessWorkerRuntimeFactory(
    config = SubProcessWorkerRuntimeConfig(
      extraArgs = listOf("--dataset-dir", config.datasetDir),
    ),
    isolationFactory = isolationFactory,
    workerJarResourcePath = "/embedded/agent-worker.jar",
  )
  private val workers = WorkerPool(config.pool, runtimes)

  override suspend fun start() {
    workers.start()
  }

  override fun create(type: ExecutionEngineType, getDataset: DatasetGetter): AgentEngine = when (type) {
    ExecutionEngineType.KOTLIN -> AgentEngineProxy(ExecutionEngineType.KOTLIN, workers)
    else -> throw IllegalArgumentException("Unknown execution engine type: $type")
  }

  override fun close() {
    workers.close()
  }
}
