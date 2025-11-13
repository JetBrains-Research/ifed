package org.jetbrains.ifed.driver.client

import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import kotlin.concurrent.atomics.ExperimentalAtomicApi

@OptIn(ExperimentalCli::class)
class Wait : Subcommand("wait", "Wait for federated compute task result") {
  val log: Logger = LoggerFactory.getLogger(Wait::class.java)
  val agentPath by argument(ArgType.String, fullName = "agent-path")

  @OptIn(ExperimentalAtomicApi::class)
  override fun execute() {
  }
}
