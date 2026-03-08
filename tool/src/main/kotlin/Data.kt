package org.jetbrains.ifed.tool

import kotlinx.cli.ArgParser
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand


@OptIn(ExperimentalCli::class)
class Data : Subcommand("data", "Dataset management commands") {
  companion object {
    val children = listOf(DataSpec(), DataSet(), DataList(), DataInfo())
    val index = children.associateBy { it.name }

    @OptIn(ExperimentalCli::class)
    fun tryHelp(args: List<String>): Boolean {
      if (args.size < 3) return false
      if (args[0] != "data") return false
      if (!args.contains("--help") && !args.contains("-h")) return false
      val subcmdName = args[1]
      val factory = index[subcmdName] ?: return false
      val parser = ArgParser("ifed data")
      parser.subcommands(factory)
      parser.parse(args.drop(1).toTypedArray())
      return true
    }
  }

  init {
    subcommands(*children.toTypedArray())
  }

  override fun execute() {}
}
