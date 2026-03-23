package org.jetbrains.ifed.tool

import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import java.io.File
import java.nio.file.Files
import java.nio.file.Paths

@OptIn(ExperimentalCli::class)
class TaskViewCmd : Subcommand("view", "View deserialized state from a binary protobuf file") {
  private val taskDir by argument(
    ArgType.String,
    fullName = "task-dir",
    description = "Directory containing Kotlin plan files"
  )

  private val stateFile by argument(
    ArgType.String,
    fullName = "state-file",
    description = "Path to the binary state file to deserialize"
  )

  override fun execute() {
    val dir = File(taskDir)
    if (!dir.exists() || !dir.isDirectory) {
      error("Directory '$taskDir' does not exist or is not a directory")
    }

    val state = File(stateFile)
    if (!state.exists() || !state.isFile) {
      error("State file '$stateFile' does not exist or is not a file")
    }

    val tempDir = Files.createTempDirectory("ifed-test-")
    try {
      val typeFile = File(taskDir, "type")
      if (!typeFile.exists()) {
        error("File 'type' not found in '$taskDir'. Run 'ifed task kotlin' or 'ifed task pytorch' to create a task directory.")
      }
      val raw = typeFile.readText().trim()
      val engineType = runCatching { ExecutionEngineType.valueOf(raw) }.getOrElse {
        error("Unknown engine type '$raw' in $taskDir/type. Valid types: ${ExecutionEngineType.entries.joinToString { it.name }}")
      }
      val plan = TaskPlan.create(Paths.get(taskDir), engineType, tempDir)
      val result = plan.view(Paths.get(stateFile))
      println(result)
    } finally {
      tempDir.toFile().deleteRecursively()
    }
  }
}
