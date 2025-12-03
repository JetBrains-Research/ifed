package org.jetbrains.ifed.agent.core

interface SystemSupervisor {
  suspend fun waitForLowLoad()
  suspend fun waitForHighLoad()
}
