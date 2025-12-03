package org.jetbrains.ifed.agent.core

import org.jetbrains.ifed.assigner.api.http.AgentTask
import java.nio.file.Path

interface TaskExecutor {
  suspend fun execute(task: AgentTask): Path
}
