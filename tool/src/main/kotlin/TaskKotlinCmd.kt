package org.jetbrains.ifed.tool

import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand
import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType

@OptIn(ExperimentalCli::class)
class TaskKotlinCmd : Subcommand("kotlin", "Create new Kotlin federated task") {
  private val taskName by argument(ArgType.String, fullName = "task-name", description = "Name of the task directory")

  override fun execute() = runBlocking { scaffoldTask(taskName, ExecutionEngineType.KOTLIN) }
}
