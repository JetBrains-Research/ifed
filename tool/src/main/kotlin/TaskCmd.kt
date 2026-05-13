package org.jetbrains.ifed.tool

import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand

@OptIn(ExperimentalCli::class)
class TaskCmd : Subcommand("task", "Federated task commands") {
  companion object {
    fun children() = listOf(
      TaskKotlinCmd(), TaskPytorchCmd(), TaskSyncCmd(),
      TaskRunCmd(), TaskWaitCmd(), TaskStatusCmd(), TaskTestCmd(), TaskViewCmd(), TaskLogsCmd(),
    )

    private fun printServerEndpoints() {
      println("Well-known server endpoints:")
      println("  production:      https://ifed.jbf.app")
      println("  staging:         https://stgn.ifed.jbf.app")
      println("  development:")
      println("    env:           STORAGE_TYPE=http STORAGE_HTTP_ENDPOINT=http://localhost:50003")
      println("    docker:        http://localhost:50004")
      println("    docker/auth:   http://localhost:50080")
      println("    local:         http://localhost:55004")
    }

    fun tryHelp(args: List<String>) {
      val isHelp = args.contains("--help") || args.contains("-h") || args.size == 2
      if (args.firstOrNull() == "task" && args.getOrNull(1) == "run" && isHelp) {
        printServerEndpoints()
      }

      trySubcommandHelp(args, "task", children().associateBy { it.name })
    }
  }

  init {
    subcommands(*children().toTypedArray())
  }

  override fun execute() {}
}
