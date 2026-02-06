package org.jetbrains.ifed.agent.factory

import org.jetbrains.ifed.agent.core.AgentStatus

interface AgentPluginApi : AutoCloseable {
  fun start()
  fun status(): AgentStatus
  suspend fun stop(): AgentStatus
}
