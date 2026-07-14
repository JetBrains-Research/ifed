package org.jetbrains.ifed.tool

import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand
import kotlinx.cli.default
import org.jetbrains.ifed.agent.hive.parseAgents
import org.jetbrains.ifed.common.std.awaitTermSignal
import org.jetbrains.ifed.common.std.deleteRecursivelyNoFollow
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists

@OptIn(ExperimentalCli::class)
class ServerCmd : Subcommand("server", "Start IFED server") {
  companion object {
    private val log = LoggerFactory.getLogger(ServerCmd::class.java)
  }

  private val port by option(
    ArgType.Int,
    fullName = "port",
    shortName = "p",
    description = "HTTP server port",
  ).default(0)

  private val workDirPath by option(
    ArgType.String,
    fullName = "work-dir",
    description = "Working directory for artifacts and state (default: temp dir)",
  )

  private val debug by option(
    ArgType.Boolean,
    fullName = "debug",
    description = "Enable debug logging",
  ).default(false)

  private val agentsPath by option(
    ArgType.String,
    fullName = "agents",
    description = "Path to a simulation.yaml describing agents and their datasets; " +
      "the server hosts these agents so external clients can drive real federated tasks against them",
  )

  private val readyJson by option(
    ArgType.Boolean,
    fullName = "ready-json",
    description = "Print a machine-readable readiness line ({\"event\":\"ready\",...}) once serving; " +
      "used by ifed.Simulation and ifed run to obtain the actual endpoint",
  ).default(false)

  override fun execute() {
    configureStdoutLogging(debug)
    val workDir = workDirPath?.let { Path.of(it).toAbsolutePath().normalize() }
      ?: Files.createTempDirectory("ifed-server-")

    Files.createDirectories(workDir)
    log.info("Work directory: $workDir")

    val agentConfigs = agentsPath?.let {
      val file = Path.of(it).toAbsolutePath().normalize()
      require(file.exists()) { "Agents spec not found: $file" }
      parseAgents(file.toFile())
    } ?: emptyList()
    log.info("Hosting ${agentConfigs.size} agent(s)")

    Simulator(workDir, agentConfigs).use { simulator ->
      simulator.start()
      simulator.startHttpServer(port)
      val endpoint = "http://localhost:${simulator.resolvedPort}"
      // Human-readable marker (scraped by older SDKs) + optional machine-readable line.
      println("Server running at $endpoint")
      if (readyJson) {
        val escapedWorkDir = workDir.toString().replace("\\", "\\\\").replace("\"", "\\\"")
        println("{\"event\":\"ready\",\"endpoint\":\"$endpoint\",\"workDir\":\"$escapedWorkDir\"}")
      }
      println("Work directory: $workDir")
      println("Press Ctrl+C to stop")
      System.out.flush()
      awaitTermSignal()
    }

    if (workDirPath == null) {
      deleteRecursivelyNoFollow(workDir)
    }
  }
}
