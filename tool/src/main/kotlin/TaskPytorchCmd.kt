package org.jetbrains.ifed.tool

import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand
import kotlinx.cli.default
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType

@OptIn(ExperimentalCli::class)
class TaskPytorchCmd : Subcommand("pytorch", "Create new PyTorch federated task") {
  private val taskName by argument(ArgType.String, fullName = "task-name", description = "Name of the task directory")

  private val server by option(
    ArgType.String,
    fullName = "server",
    description = "IFED server alias or URL used to provision the venv (default: prod)",
  ).default("prod")

  override fun execute() = scaffoldTask(taskName, ExecutionEngineType.PYTORCH, server)
}
