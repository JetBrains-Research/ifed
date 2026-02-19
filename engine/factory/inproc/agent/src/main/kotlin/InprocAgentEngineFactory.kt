package org.jetbrains.ifed.engine.factory.inproc.agent

import org.jetbrains.ifed.dataset.api.DatasetStorageView
import org.jetbrains.ifed.engine.api.agent.AgentEngineFactory
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.engine.kotlin.agent.KotlinAgentEngine

// todo: pass getDataset thru ctro args
class InprocAgentEngineFactory(private val datasets: DatasetStorageView) : AgentEngineFactory {
  override suspend fun start() {}

  override fun create(type: ExecutionEngineType) = when (type) {
    ExecutionEngineType.KOTLIN -> KotlinAgentEngine(datasets)
    else -> throw IllegalArgumentException("Unknown execution engine type: $type")
  }

  override fun close() {}
}
