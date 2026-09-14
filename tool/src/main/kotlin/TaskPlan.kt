package org.jetbrains.ifed.tool

import org.jetbrains.ifed.common.serialize.yamlMapper
import org.jetbrains.ifed.driver.api.http.DriverApi
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readLines

private val sharedYamlMapper = yamlMapper()

data class PlanArtifacts(
  val serverPlan: Path,
  val agentPlan: Path,
  val initialState: Path? = null,
)

interface TaskPlan {
  companion object {
    fun create(taskDir: Path, engine: ExecutionEngineType, tmpDir: Path, workspace: String? = null): TaskPlan {
      return when (engine) {
        ExecutionEngineType.KOTLIN -> KotlinTaskPlan(taskDir, tmpDir)
        ExecutionEngineType.PYTORCH -> PytorchTaskPlan(taskDir, tmpDir, workspace)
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

  /** Resolves the task's environment; `runtime()` and `compile()` both read what it provisions. */
  suspend fun prepare(verbose: Boolean = true)
  /** What this plan is compiled against, keyed as the executor catalog reports it. */
  fun runtime(): Map<String, String>
  suspend fun compile(inputDir: Path? = null): PlanArtifacts
  fun template(): Path

  /** Runs the plan's `export()` on the final state; removes the raw state file when it converted it. */
  suspend fun export(stateFile: Path, outDir: Path)
  fun datasetFields(): Map<String, Map<String, String>>
  suspend fun test()

  val simulationHint: String
  val engine: ExecutionEngineType
  val filename: String
  val sourceName: String

  /** False when init() runs at compile time and ships as the task's sourceState instead. */
  val serverComputesInitialState: Boolean
}

fun isAllComments(path: Path): Boolean =
  path.readLines().all { it.isBlank() || it.trimStart().startsWith("#") }

fun parseTaskSpec(taskDir: Path): TaskSpec {
  val taskYaml = taskDir.resolve("task.yaml")
  if (!taskYaml.exists() || isAllComments(taskYaml)) return TaskSpec()
  val tree = sharedYamlMapper.readTree(taskYaml.toFile())
  require(!tree.has("require")) {
    "task.yaml no longer supports a 'require:' block — move its fields " +
      "(gpu, memoryMb, cpuCount, engineVersion, runtimeVersion, …) to the top level"
  }
  return sharedYamlMapper.treeToValue(tree, TaskSpec::class.java) ?: TaskSpec()
}
