package org.jetbrains.ifed.agent.core

import org.jetbrains.ifed.dataset.api.DatasetStorage

interface AgentApi : AutoCloseable {
  val datasetStorage: DatasetStorage
  fun start()
  fun status(): AgentStatus
  suspend fun stop(): AgentStatus
}
