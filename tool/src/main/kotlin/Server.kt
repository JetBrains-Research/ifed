package org.jetbrains.ifed.tool

import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand
import kotlinx.cli.default
import org.jetbrains.ifed.common.std.awaitTermSignal
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import kotlin.system.exitProcess

@OptIn(ExperimentalCli::class)
class Server : Subcommand("server", "Start IFED server") {
  companion object {
    private val log = LoggerFactory.getLogger(Server::class.java)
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

  override fun execute() {
    configureStdoutLogging(debug)
    val workDir = workDirPath?.let { Path.of(it).toAbsolutePath().normalize() }
      ?: Files.createTempDirectory("ifed-server-")

    Files.createDirectories(workDir)
    log.info("Work directory: $workDir")

    Simulator(workDir).use { simulator ->
      simulator.start()
      simulator.startHttpServer(port)
      println("Server running at http://localhost:${simulator.resolvedPort}")
      println("Work directory: $workDir")
      println("Press Ctrl+C to stop")
      awaitTermSignal()
    }

    if (workDirPath == null) {
      workDir.toFile().deleteRecursively()
    }
    exitProcess(0)
  }
}
