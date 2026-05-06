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
import java.io.File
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
    description = "Path to datastore directory or datasets YAML file",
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

  private val shareLog by option(
    ArgType.Boolean,
    fullName = "share-log",
    description = "Enable sharing agent logs with the server",
  ).default(false)

  private val credential by option(
    ArgType.String,
    fullName = "credential",
    description = "Bearer credential sent on every assigner request (JB License Manager JWT or API key). Falls back to env IFED_AGENT_CREDENTIAL.",
  )

  private val shareLogLevel by option(
    ArgType.String,
    fullName = "share-log-level",
    description = "Minimum log level to share (TRACE/DEBUG/INFO/WARN/ERROR)",
  ).default("INFO")

  private val withCuda by option(
    ArgType.Boolean,
    fullName = "with-cuda",
    description = "Enable support for CUDA (e.g. pytorch) in the agent (default: false)",
  ).default(false)

  override fun execute() {
    configureStdoutLogging(debug)

    val serverEndpoint = resolveServer(server)
    val uri = URI.create(serverEndpoint)
    require(uri.scheme in listOf("http", "https")) {
      "Server URL must use http or https scheme: $serverEndpoint"
    }

    val storeFile = File(store)
    val isYaml = storeFile.isFile && (storeFile.extension == "yaml" || storeFile.extension == "yml")
    var tmpDatastore: Path? = null

    val datastore: Path = if (isYaml) {
      val specs = parseDatasetYaml(storeFile)
      val tmpDir = Files.createTempDirectory("ifed-datastore-")
      tmpDatastore = tmpDir
      createDatastoreFromSpecs(specs, tmpDir)
      tmpDir
    } else {
      val path = Path.of(store).toRealPath()
      require(path.isDirectory()) {
        "Datastore path does not exist or is not a directory: $store"
      }
      path
    }

    val effectiveCredential = credential ?: System.getenv("IFED_AGENT_CREDENTIAL")
    val logSharingEnabled = shareLog
    if (!logSharingEnabled && shareLogLevel != "INFO") {
      System.err.println("\u001B[33mWarning: --share-log-level set but --share-log is not enabled. Add --share-log to enable log sharing.\u001B[0m")
    }
    val cacheDir = Files.createTempDirectory("ifed-agent-")
    val agent = runBlocking(Dispatchers.IO) {
      AgentFactory.create(
        AgentConfig(
          serverEndpoint = serverEndpoint,
          population = population,
          version = Version.parse(version),
          cacheDir = cacheDir,
          datastoreDir = datastore,
          shareLog = logSharingEnabled,
          shareLogLevel = shareLogLevel,
          credential = effectiveCredential,
          allowPytorchCuda = withCuda
        )
      )
    }

    val gray = "\u001B[90m"
    val reset = "\u001B[0m"
    try {
      println("${gray}Agent started")
      println("  Server: $serverEndpoint")
      println("  Datastore: $datastore")
      if (isYaml) println("  (created from YAML: ${storeFile.absolutePath})")
      println("  Population: $population")
      if (effectiveCredential != null) println("  Auth: credential set")
      if (logSharingEnabled) println("  Log sharing: enabled (level=$shareLogLevel)")
      println("Press Ctrl+C to stop$reset")
      agent.start()
      awaitTermSignal()
    } finally {
      agent.close()
      cacheDir.toFile().deleteRecursively()
      tmpDatastore?.toFile()?.deleteRecursively()
    }
  }
}
