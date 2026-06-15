package org.jetbrains.ifed.tool

import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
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

  private val workspace by option(
    ArgType.String,
    fullName = "workspace",
    description = "uv workspace root directory (the task must be a member); .venv and uv run from here",
  )

  override fun execute() = runBlocking {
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
      val taskPath = Paths.get(taskDir)
      val workspaceDir = resolveWorkspace(workspace, taskPath)
      val plan = TaskPlan.create(taskPath, TaskPlan.parseEngineType(taskPath), tempDir, workspaceDir)
      val result = plan.view(Paths.get(stateFile))
      println(result)
    } finally {
      tempDir.toFile().deleteRecursively()
    }
  }
}
