package org.jetbrains.ifed.tool

import kotlinx.cli.ArgParser
import kotlinx.cli.ExperimentalCli

@OptIn(ExperimentalCli::class)
fun main(args: Array<String>) {
  val parser = ArgParser("task")
  parser.subcommands(Start(), Status(), Wait(), Exec())
  parser.parse(args)
}
