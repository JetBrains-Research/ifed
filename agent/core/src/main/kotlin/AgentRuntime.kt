package org.jetbrains.ifed.agent.core

data class AgentStatus(
  val pid: Long,
  val output: String,
  val exitCode: Int?,
  val alive: Boolean = exitCode == null
)

interface AgentRuntime : AutoCloseable {
  suspend fun start(): Unit
  suspend fun status(): AgentStatus
  suspend fun stop(): AgentStatus
}
