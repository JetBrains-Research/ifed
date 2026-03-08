package org.jetbrains.ifed.tool

import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand
import kotlinx.cli.default
import org.jetbrains.ifed.common.std.resource
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import java.io.File

@OptIn(ExperimentalCli::class)
class TaskNew : Subcommand("new", "Create new federated task directory with templates") {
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
    val createdFiles = mutableListOf<Pair<String, String>>()
    for (filename in listOf("task.yaml", "agents.yaml")) {
      val file = File(taskDir, filename)
      val template = resource(this, "templates/$filename")
      file.writeText(template)
      val description = when (filename) {
        "task.yaml" -> "Task configuration (population, iterations, policies...)"
        "agents.yaml" -> "Simulation agents configuration"
        else -> ""
      }
      createdFiles.add(file.name to description)
    }

    TaskPlan.create(taskDir.toPath(), taskType, taskDir.toPath()).template()
    createdFiles.add("Plan.kt" to "Kotlin DSL plan (server & agent engines)")
    val typeFile = File(taskDir, "type")
    typeFile.writeText(taskType.name)
    println("Task successfully created!")
    println("$taskName/")
    val targetColumn = "   ifed task run $taskName               ".length
    createdFiles.forEachIndexed { index, (fileName, description) ->
      val isLast = index == createdFiles.size - 1
      val prefix = if (isLast) "└── " else "├── "
      val currentLength = prefix.length + fileName.length
      val padding = " ".repeat(targetColumn - currentLength)
      println("$prefix$fileName$padding # $description")
    }

    println("\nNext steps:")
    println("   ifed test $taskName                   # Run test() function from Plan.kt")
    println("   ifed task run $taskName               # Run task in simulated environment")
    println("   ifed task run $taskName --server URL  # Run task in remote environment")
    println("   ifed view $taskName PATH              # View task result")

    println("\nDocumentation:")
    println("   https://github.com/JetBrains-Research/ifed/blob/main/README.md#using-the-ifed-tool")
  }
}
