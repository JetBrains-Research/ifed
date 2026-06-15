package org.jetbrains.ifed.tool

import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import java.nio.file.Paths

@OptIn(ExperimentalCli::class)
class TaskPlayCmd : Subcommand("play", "Compile and run test() function from Kotlin files in directory") {
  private val taskDir by argument(
    ArgType.String,
    fullName = "task-dir",
    description = "Directory containing Kotlin files"
  )

  private val workspace by option(
    ArgType.String,
    fullName = "workspace",
    description = "uv workspace root directory (the task must be a member); .venv and uv run from here",
  )

  override fun execute() {
    val dir = File(taskDir)
    if (!dir.exists() || !dir.isDirectory) {
      error("Directory '$taskDir' does not exist or is not a directory")
    }

    val tempDir = Files.createTempDirectory("ifed-play-")
    try {
      val taskPath = Paths.get(taskDir)
      val workspaceDir = resolveWorkspace(workspace, taskPath)
      val plan = TaskPlan.create(taskPath, TaskPlan.parseEngineType(taskPath), tempDir, workspaceDir)
      runBlocking { plan.test() }
    } catch (e: Exception) {
      System.err.println("Error during execution:")
      e.printStackTrace()
      throw e
    } finally {
      tempDir.toFile().deleteRecursively()
    }
  }
}
