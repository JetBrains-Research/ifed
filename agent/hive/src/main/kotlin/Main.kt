package org.jetbrains.ifed.agent.hive

import kotlinx.cli.ArgParser
import kotlinx.cli.ExperimentalCli

@OptIn(ExperimentalCli::class)
fun main(args: Array<String>) {
  val parser = ArgParser("hive")
  val v2Support = System.getenv("V2_SUPPORT")?.toBoolean() ?: false

  parser.subcommands(Prepare(v2Support), Start(v2Support))
  parser.parse(args)
}
