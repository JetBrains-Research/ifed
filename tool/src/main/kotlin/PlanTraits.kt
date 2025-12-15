package org.jetbrains.ifed.tool

import kotlinx.io.bytestring.ByteString
import org.jetbrains.ifed.agent.hive.AgentConfig
import org.jetbrains.ifed.engine.api.ExecutionEngineType
import java.io.File
import java.nio.file.Path

interface PlanTraits {
  fun serialize(): ByteString
  fun makeAgentSimulationConfig(): List<AgentConfig> // todo: remove from here

  val engineType: ExecutionEngineType
}

// todo: make better, with one iface
interface PlanTraitsFactory {
  companion object {
    fun create(engineType: ExecutionEngineType): PlanTraitsFactory {
      return when (engineType) {
        ExecutionEngineType.KOTLIN -> KotlinTaskFactory()
        else -> error("Unsupported task type: $engineType")
      }
    }
  }

  fun createTraits(taskDir: File): PlanTraits
  fun createPlanTemplate(taskDir: File): Path
}
