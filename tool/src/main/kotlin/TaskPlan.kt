package org.jetbrains.ifed.tool

import kotlinx.io.bytestring.ByteString
import org.jetbrains.ifed.engine.api.ExecutionEngineType
import java.nio.file.Path

interface TaskPlan {
  companion object {
    fun create(dir: Path, engine: ExecutionEngineType): TaskPlan {
      return when (engine) {
        ExecutionEngineType.KOTLIN -> KotlinPlan(dir)
        else -> error("Unsupported task type: $engine")
      }
    }
  }

  fun serialize(): ByteString
  fun template(): Path
  fun view(stateFile: Path): String

  val engine: ExecutionEngineType
  val filename: String
}

