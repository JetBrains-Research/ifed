package org.jetbrains.ifed.engine.api.agent

import org.jetbrains.ifed.engine.api.common.ExecutionEngineType

interface AgentEngineFactory : AutoCloseable {
  suspend fun start()
  fun create(type: ExecutionEngineType, getDataset: DatasetGetter): AgentEngine
}
