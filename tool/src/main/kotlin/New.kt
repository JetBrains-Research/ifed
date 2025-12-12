package org.jetbrains.ifed.tool

import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand
import java.io.File

@OptIn(ExperimentalCli::class)
class New : Subcommand("new", "Create new federated task directory with templates") {
  private val taskName by argument(ArgType.String, fullName = "task-name", description = "Name of the task directory")

  override fun execute() {
    val taskDir = File(taskName)

    if (taskDir.exists()) {
      error("Directory '$taskName' already exists")
    }

    taskDir.mkdirs()
    println("Created directory: $taskName")

    // Create task.yaml
    val taskYaml = File(taskDir, "task.yaml")
    val taskYamlTemplate = loadTemplate("templates/task.yaml")
    taskYaml.writeText(taskYamlTemplate)
    println("Created: ${taskYaml.path}")

    // Create Task.kt
    val taskKt = File(taskDir, "Task.kt")
    val taskKtTemplate = loadTemplate("templates/Task.kt")
    taskKt.writeText(taskKtTemplate)
    println("Created: ${taskKt.path}")

    // Create Task.main.kts (executable script for local testing)
    try {
      val taskMainKts = File(taskDir, "Task.main.kts")
      val taskMainKtsTemplate = loadTemplate("templates/Task.main.kts")
      taskMainKts.writeText(taskMainKtsTemplate)
      taskMainKts.setExecutable(true)
      println("Created: ${taskMainKts.path}")
    } catch (e: Exception) {
      // Task.main.kts is optional
    }
  }

  private fun loadTemplate(path: String): String {
    return javaClass.classLoader.getResourceAsStream(path)?.bufferedReader()?.readText()
      ?: error("Template not found: $path")
  }
}
