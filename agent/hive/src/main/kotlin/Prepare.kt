package org.jetbrains.ifed.agent.hive

import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand
import kotlinx.coroutines.runBlocking
import java.nio.file.Paths

@OptIn(ExperimentalCli::class)
class Prepare(val v2Support: Boolean) : Subcommand("prepare", "Fetch agent") {
  val version by argument(ArgType.String, fullName = "version")
  val target by argument(ArgType.String, fullName = "target")
  val manager = AgentHiveControl(v2Support)

  override fun execute() {
    if (!v2Support) {
      runBlocking {
        manager.downloadBinary(version, Paths.get(target))
      }
    }
  }
}
