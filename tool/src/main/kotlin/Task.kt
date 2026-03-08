package org.jetbrains.ifed.tool

import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand

@OptIn(ExperimentalCli::class)
class Task : Subcommand("task", "Federated task commands") {
  companion object {
    val children = listOf(TaskNew(), TaskRun(), TaskWait(), TaskStatus(), TaskTest(), TaskView())
    val index = children.associateBy { it.name }

    private fun printServerEndpoints() {
      println("Well-known server endpoints:")
      println("  staging:         https://stgn.ifed.jbf.app")
      println("  development:")
      println("    env:           STORAGE_TYPE=http STORAGE_HTTP_ENDPOINT=http://localhost:50003")
      println("    docker:        http://localhost:50004")
      println("    docker/auth:   http://localhost:50080")
      println("    local:         http://localhost:55004")
    }

    fun tryHelp(args: List<String>) {
      if (args.firstOrNull() == "task" && args.getOrNull(1) == "run" && args.contains("--help")) {
        printServerEndpoints()
      }

      trySubcommandHelp(args, "task", index)
    }
  }

  init {
    subcommands(*children.toTypedArray())
  }

  override fun execute() {}
}
