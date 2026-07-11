package org.jetbrains.ifed.tool

import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand

@OptIn(ExperimentalCli::class)
class TaskCmd : Subcommand("task", "Federated task commands") {
  companion object {
    fun children() = listOf(
      TaskKotlinCmd(), TaskPytorchCmd(),
      TaskRunCmd(), TaskStatusCmd(), TaskPlayCmd(), TaskLogsCmd(),
    )

    fun tryHelp(args: List<String>) {
      trySubcommandHelp(args, "task", children().associateBy { it.name })
    }
  }

  init {
    subcommands(*children().toTypedArray())
  }

  override fun execute() {}
}
