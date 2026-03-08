package org.jetbrains.ifed.tool

import kotlinx.cli.ArgParser
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand

@OptIn(ExperimentalCli::class)
fun trySubcommandHelp(args: List<String>, commandName: String, index: Map<String, Subcommand>): Boolean {
  if (args.size < 3) return false
  if (args[0] != commandName) return false
  if (!args.contains("--help") && !args.contains("-h")) return false
  val subcmdName = args[1]
  val subcmd = index[subcmdName] ?: return false
  val parser = ArgParser("ifed $commandName")
  parser.subcommands(subcmd)
  parser.parse(args.drop(1).toTypedArray())
  return true
}

@OptIn(ExperimentalCli::class)
class Data : Subcommand("data", "Dataset management commands") {
  companion object {
    val children = listOf(DataSpec(), DataSet(), DataList(), DataInfo(), DataRead())
    val index = children.associateBy { it.name }

    fun tryHelp(args: List<String>) = trySubcommandHelp(args, "data", index)
  }

  init {
    subcommands(*children.toTypedArray())
  }

  override fun execute() {}
}
