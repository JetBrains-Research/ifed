package org.jetbrains.ifed.tool

import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand
import kotlinx.cli.default
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.agent.factory.AgentConfig
import org.jetbrains.ifed.agent.factory.AgentFactory
import org.jetbrains.ifed.common.std.awaitTermSignal
import org.jetbrains.ifed.population.Version
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.isDirectory

@OptIn(ExperimentalCli::class)
class AgentCmd : Subcommand("agent", "Start IFED agent") {
  private val server by argument(
    ArgType.String,
    fullName = "server",
    description = "IFED server URL (e.g. http://localhost:8080)",
  )

  private val store by argument(
    ArgType.String,
    fullName = "store",
    description = "Path to datastore directory (created via 'ifed data set')",
  )

  private val population by option(
    ArgType.String,
    fullName = "population",
    description = "Population name",
  ).default("/")

  private val debug by option(
    ArgType.Boolean,
    fullName = "debug",
    description = "Enable debug logging",
  ).default(false)

  private val version by option(
    ArgType.String,
    shortName = "v",
    fullName = "version",
    description = "Agent version",
  ).default("1.0.0")

  override fun execute() {
    configureStdoutLogging(debug)

    val uri = URI.create(server)
    require(uri.scheme in listOf("http", "https")) {
      "Server URL must use http or https scheme: $server"
    }

    val datastore = Path.of(store).toRealPath()
    require(datastore.isDirectory()) {
      "Datastore path does not exist or is not a directory: $store"
    }

    val cacheDir = Files.createTempDirectory("ifed-agent-")
    val agent = runBlocking(Dispatchers.IO) {
      AgentFactory.create(
        AgentConfig(
          serverEndpoint = server,
          population = population,
          version = Version.parse(version),
          cacheDir = cacheDir,
          datastoreDir = datastore,
        )
      )
    }

    try {
      agent.start()
      println("Agent started")
      println("  Server: $server")
      println("  Datastore: $datastore")
      println("  Population: $population")
      println("Press Ctrl+C to stop")
      awaitTermSignal()
    } finally {
      agent.close()
      cacheDir.toFile().deleteRecursively()
    }
  }
}
