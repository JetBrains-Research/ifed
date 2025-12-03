package org.jetbrains.ifed.agent.core

import org.jetbrains.ifed.assigner.api.http.AgentTask
import java.nio.file.Path

class TaskExecutor {
  suspend fun execute(task: AgentTask): Path {
    //task.engine.type
    // todo
    return Path.of("")
  }
}
