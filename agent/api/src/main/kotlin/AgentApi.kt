package org.jetbrains.ifed.agent.api

import org.jetbrains.ifed.dataset.api.DatasetWriter
import org.jetbrains.ifed.dataset.api.RetentionPolicy

data class AgentStatus(
  val pid: Long,
  val output: String,
  val exitCode: Int?,
  val alive: Boolean = exitCode == null
)

interface AgentApi : AutoCloseable {
  fun openDataset(name: String, retention: RetentionPolicy): DatasetWriter
  fun start()
  fun status(): AgentStatus
  suspend fun stop(): AgentStatus
}
