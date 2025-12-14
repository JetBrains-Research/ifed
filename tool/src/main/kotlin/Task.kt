package org.jetbrains.ifed.tool

import kotlinx.io.bytestring.ByteString
import kotlinx.io.files.Path
import org.jetbrains.ifed.agent.hive.AgentConfig
import org.jetbrains.ifed.engine.api.ExecutionEngineType
import java.io.File

interface Task { // todo: bad name, rename
  fun serializePlan(): ByteString
  fun simulateAgents(): List<AgentConfig>
}

interface TaskFactory {
  companion object {
    fun create(engineType: ExecutionEngineType): TaskFactory {
      return when (engineType) {
        ExecutionEngineType.KOTLIN -> KotlinTaskFactory()
        else -> error("Unsupported task type: $engineType")
      }
    }
  }

  fun createTask(taskDir: File): Task
  fun createPlanTemplate(taskDir: File): Path
}
