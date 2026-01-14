package org.jetbrains.ifed.tool

import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand
import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.engine.api.ExecutionEngineType
import org.jetbrains.ifed.engine.kotlin.ParsedPlan
import java.io.File
import java.nio.file.Paths

@OptIn(ExperimentalCli::class)
class Test : Subcommand("test", "Compile and run test() function from Kotlin files in directory") {
  private val taskDir by argument(
    ArgType.String,
    fullName = "task-dir",
    description = "Directory containing Kotlin files"
  )

  override fun execute() {
    val dir = File(taskDir)
    if (!dir.exists() || !dir.isDirectory) {
      error("Directory '$taskDir' does not exist or is not a directory")
    }

    val plan = TaskPlan.create(Paths.get(taskDir), ExecutionEngineType.KOTLIN)
    val jarBytes = plan.serialize()
    val parsedPlan = ParsedPlan(jarBytes)

    try {
      runBlocking {
        parsedPlan.test()
      }
    } catch (e: Exception) {
      System.err.println("Error during execution:")
      e.printStackTrace()
      throw e
    }
  }
}
