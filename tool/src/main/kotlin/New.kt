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

    val taskYaml = File(taskDir, "task.yaml")
    val taskYamlTemplate = loadTemplate("templates/task.yaml")
    taskYaml.writeText(taskYamlTemplate)
    println("Created: ${taskYaml.path}")

    val planKt = File(taskDir, "Plan.kt")
    val planKtTemplate = loadTemplate("templates/Plan.kt")
    planKt.writeText(planKtTemplate)
    println("Created: ${planKt.path}")
  }

  private fun loadTemplate(path: String): String {
    return javaClass.classLoader.getResourceAsStream(path)?.bufferedReader()?.readText()
      ?: error("Template not found: $path")
  }
}
