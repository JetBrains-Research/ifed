package org.jetbrains.ifed.agent.hive

import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand
import kotlinx.coroutines.runBlocking
import java.nio.file.Paths

@OptIn(ExperimentalCli::class)
class Prepare : Subcommand("prepare", "Fetch agent") {
  val version by argument(ArgType.String, fullName = "version")
  val target by argument(ArgType.String, fullName = "target")
  val manager = AgentHiveControl()

  override fun execute() {
    val v2Support = System.getenv("V2_SUPPORT")?.toBoolean() ?: false
    if (!v2Support) {
      runBlocking {
        manager.downloadBinary(version, Paths.get(target))
      }
    }
  }
}
