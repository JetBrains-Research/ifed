package org.jetbrains.ifed.tool

import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand

@OptIn(ExperimentalCli::class)
class Data : Subcommand("data", "Dataset management commands") {
  init {
    subcommands(DataSpec(), DataSet(), DataList(), DataInfo())
  }

  override fun execute() {}
}
