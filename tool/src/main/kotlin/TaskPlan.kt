package org.jetbrains.ifed.tool

import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import java.nio.file.Path

interface TaskPlan {
  companion object {
    fun create(taskDir: Path, engine: ExecutionEngineType, tmpDir: Path): TaskPlan {
      return when (engine) {
        ExecutionEngineType.KOTLIN -> KotlinPlan(taskDir, tmpDir)
        else -> error("Unsupported task type: $engine")
      }
    }
  }

  fun serialize(): Path
  fun template(): Path
  fun view(stateFile: Path): String
  fun datasetFields(): Map<String, Map<String, String>>
  suspend fun test()

  val simulationHint: String

  val engine: ExecutionEngineType
  val filename: String
}

