package org.jetbrains.ifed.tool

import kotlinx.cli.ArgParser
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand

@OptIn(ExperimentalCli::class)
fun trySubcommandHelp(args: List<String>, commandName: String, index: Map<String, Subcommand>): Boolean {
  if (args.isEmpty()) return false
  if (args[0] != commandName) return false
  val subArgs = args.drop(1).ifEmpty { listOf("--help") }
  if (!subArgs.contains("--help") && !subArgs.contains("-h")) return false
  val subcmdName = subArgs[0]
  val parser = ArgParser("ifed $commandName")
  if (subcmdName == "--help" || subcmdName == "-h") {
    parser.subcommands(*index.values.toTypedArray())
  } else {
    val subcmd = index[subcmdName] ?: return false
    parser.subcommands(subcmd)
  }
  parser.parse(subArgs.toTypedArray())
  return true
}

@OptIn(ExperimentalCli::class)
class DataCmd : Subcommand("data", "Dataset management commands") {
  companion object {
    fun children() = listOf(DataNewCmd(), DataStoreCmd(), DataListCmd(), DataInfoCmd(), DataReadCmd())

    fun tryHelp(args: List<String>) {
      trySubcommandHelp(args, "data", children().associateBy { it.name })
    }
  }

  init {
    subcommands(*children().toTypedArray())
  }

  override fun execute() {}
}
