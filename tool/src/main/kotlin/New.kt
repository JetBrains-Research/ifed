package org.jetbrains.ifed.tool

import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand
import org.jetbrains.ifed.common.std.resource
import org.jetbrains.ifed.engine.api.ExecutionEngineType
import java.io.File

@OptIn(ExperimentalCli::class)
class New : Subcommand("new", "Create new federated task directory with templates") {
  private val taskType by argument(
    ArgType.Choice(
      listOf(ExecutionEngineType.KOTLIN),
      { ExecutionEngineType.valueOf(it.uppercase()) },
      { it.name.lowercase() }
    ),
    fullName = "task-type",
    description = "Task type"
  )

  private val taskName by argument(ArgType.String, fullName = "task-name", description = "Name of the task directory")

  override fun execute() {
    val taskDir = File(taskName)
    if (taskDir.exists()) error("Directory '$taskName' already exists")
    taskDir.mkdirs()

    // todo: make better console graphics
    println("Created directory: $taskName")
    val taskYaml = File(taskDir, "task.yaml")
    val taskYamlTemplate = resource(this, "templates/task.yaml")
    taskYaml.writeText(taskYamlTemplate)
    println("Created: ${taskYaml.path}")

    val factory = PlanTraitsFactory.create(taskType)
    val plan = factory.createPlanTemplate(taskDir)
    println("Created: $plan")

    val typeFile = File(taskDir, "type")
    typeFile.writeText(taskType.name)
    println("Created: ${typeFile.path}")
  }
}
