package org.jetbrains.ifed.tool

import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand
import kotlinx.cli.default
import org.jetbrains.ifed.common.std.resource
import org.jetbrains.ifed.engine.api.ExecutionEngineType
import java.io.File

@OptIn(ExperimentalCli::class)
class New : Subcommand("new", "Create new federated task directory with templates") {
  private val taskType by option(
    ArgType.Choice(
      listOf(ExecutionEngineType.KOTLIN),
      { ExecutionEngineType.valueOf(it.uppercase()) },
      { it.name.lowercase() }
    ),
    fullName = "type",
    shortName = "t",
    description = "Task type (default: kotlin)"
  ).default(ExecutionEngineType.KOTLIN)

  private val taskName by argument(ArgType.String, fullName = "task-name", description = "Name of the task directory")

  override fun execute() {
    val taskDir = File(taskName)
    if (taskDir.exists()) error("Directory '$taskName' already exists")
    taskDir.mkdirs()

    // todo: make better console graphics
    println("Created directory: $taskName")
    for (filename in listOf("task.yaml", "agents.yaml")) {
      val file = File(taskDir, filename)
      val template = resource(this, "templates/$filename")
      file.writeText(template)
      println("Created: ${file.path}")
    }

    val plan = TaskPlan.create(taskDir.toPath(), taskType)
    val planPath = plan.template()
    println("Created: $planPath")

    val typeFile = File(taskDir, "type")
    typeFile.writeText(taskType.name)
    println("Created: ${typeFile.path}")
  }
}
