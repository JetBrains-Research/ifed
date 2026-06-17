package org.jetbrains.ifed.tool

import org.jetbrains.ifed.common.std.deleteRecursivelyNoFollow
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
    shortName = "w",
    description = "workspace root directory",
  )

  override fun execute() {
    val dir = File(taskDir)
    if (!dir.exists() || !dir.isDirectory) {
      error("Directory '$taskDir' does not exist or is not a directory")
    }

    val tempDir = Files.createTempDirectory("ifed-play-")
    try {
      val taskPath = Paths.get(taskDir)
      val plan = TaskPlan.create(taskPath, TaskPlan.parseEngineType(taskPath), tempDir, workspace)
      runBlocking { plan.test() }
    } catch (e: Exception) {
      System.err.println("Error during execution:")
      e.printStackTrace()
      throw e
    } finally {
      deleteRecursivelyNoFollow(tempDir)
    }
  }
}
