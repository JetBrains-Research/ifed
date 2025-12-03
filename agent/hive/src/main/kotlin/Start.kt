package org.jetbrains.ifed.agent.hive

import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand
import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.common.std.requireEnv
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.nio.file.Path
import kotlin.concurrent.atomics.ExperimentalAtomicApi

@OptIn(ExperimentalCli::class)
class Start(v2Support: Boolean) : Subcommand("start", "Start agents") {
  val log: Logger = LoggerFactory.getLogger(Start::class.java)
  val agentPath by argument(ArgType.String, fullName = "agent-path")
  val manager = AgentHiveControl(v2Support)

  @OptIn(ExperimentalAtomicApi::class)
  override fun execute() {
    val agentLimit = System.getenv("AGENT_LIMIT")?.toInt() ?: Int.MAX_VALUE
    val agents = manager.prepareRuntimes(
      serverEndpoint = requireEnv("SERVER_ENDPOINT"),
      populationDir = Path.of(requireEnv("POPULATION_BASE_DIR")),
      agentPath = Path.of(agentPath),
      sslCertificate = System.getenv("SERVER_SSL_CERT"),
      apiKey = System.getenv("SERVER_API_KEY"),
    ).take(agentLimit)

    Runtime.getRuntime().addShutdownHook(Thread {
      log.info("Shutting down agent hive")
      manager.stop()
    })

    runBlocking {
      manager.runAll(agents)
      manager.wait()
    }
  }
}
