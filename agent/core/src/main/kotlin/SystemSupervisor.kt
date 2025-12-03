package org.jetbrains.ifed.agent.core

interface SystemSupervisor {
  suspend fun waitForLowLoad()
  suspend fun waitForHighLoad()
}

class SystemSupervisorNoOp : SystemSupervisor {
  override suspend fun waitForLowLoad() {}
  override suspend fun waitForHighLoad() {}
}
