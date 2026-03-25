package org.jetbrains.ifed.tool

import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import java.nio.file.Path
import kotlin.io.path.readLines

data class PlanArtifacts(
  val serverPlan: Path,
  val agentPlan: Path,
)

interface TaskPlan {
  companion object {
    fun create(taskDir: Path, engine: ExecutionEngineType, tmpDir: Path): TaskPlan {
      return when (engine) {
        ExecutionEngineType.KOTLIN -> KotlinTaskPlan(taskDir, tmpDir)
        ExecutionEngineType.PYTORCH -> PytorchTaskPlan(taskDir, tmpDir)
        else -> error("Unsupported task type: $engine")
      }
    }
  }

  fun serialize(): PlanArtifacts
  fun template(): Path
  fun view(stateFile: Path): String
  fun datasetFields(): Map<String, Map<String, String>>
  suspend fun test()
  fun prepareInitState(statePath: Path): Path

  val simulationHint: String
  val engine: ExecutionEngineType
  val filename: String
}

fun isAllComments(path: Path): Boolean =
  path.readLines().all { it.isBlank() || it.trimStart().startsWith("#") }

