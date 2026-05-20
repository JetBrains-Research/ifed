package org.jetbrains.ifed.tool

import org.jetbrains.ifed.common.serialize.yamlMapper
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readLines

private val sharedYamlMapper = yamlMapper()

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

    fun parseEngineType(taskDir: Path): ExecutionEngineType {
      val typeFile = taskDir.resolve("type")
      if (!typeFile.exists()) {
        error("File 'type' not found in '$taskDir'. Run 'ifed task kotlin' or 'ifed task pytorch' to create a task directory.")
      }
      val raw = typeFile.toFile().readText().trim()
      return runCatching { ExecutionEngineType.valueOf(raw) }.getOrElse {
        error("Unknown engine type '$raw' in $taskDir/type. Valid types: ${ExecutionEngineType.entries.joinToString { it.name }}")
      }
    }
  }

  fun ensureEnvironment(serverAlias: String? = null) {}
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

fun parseTaskSpec(taskDir: Path): TaskSpec {
  val taskYaml = taskDir.resolve("task.yaml")
  if (!taskYaml.exists() || isAllComments(taskYaml)) return TaskSpec()
  return sharedYamlMapper.readValue(taskYaml.toFile(), TaskSpec::class.java) ?: TaskSpec()
}

