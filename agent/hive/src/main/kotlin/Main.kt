package org.jetbrains.ifed.agent.hive

import kotlinx.cli.ArgParser
import kotlinx.cli.ExperimentalCli

@OptIn(ExperimentalCli::class)
fun main(args: Array<String>) {
    val parser = ArgParser("hive")
    parser.subcommands(Prepare(), Start())
    parser.parse(args)
}