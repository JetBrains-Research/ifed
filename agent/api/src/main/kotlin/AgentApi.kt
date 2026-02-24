package org.jetbrains.ifed.agent.api

import org.jetbrains.ifed.dataset.api.DatasetWriter
import org.jetbrains.ifed.dataset.api.RetentionPolicy

interface AgentApi : AutoCloseable {
  fun openDataset(name: String, retention: RetentionPolicy): DatasetWriter
  fun start()
  suspend fun stop()
}
