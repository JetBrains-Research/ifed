package org.jetbrains.ifed.tool

import kotlinx.cli.ArgParser
import kotlinx.cli.ExperimentalCli

@OptIn(ExperimentalCli::class)
fun main(args: Array<String>) {
  val parser = ArgParser("task")
  parser.subcommands(New(), Start(), Status(), Wait(), Test())
  parser.parse(args)
}
