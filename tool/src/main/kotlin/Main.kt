package org.jetbrains.ifed.tool

import kotlinx.cli.ArgParser
import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.system.exitProcess

private fun printVersion() {
  val version = VersionChecker.getCurrentVersion()
  val buildTime = getBuildTime()
  println("Version: $version")
  println("Built: $buildTime")
}

private fun printDriverEndpoints() {
  println("Well-known driver endpoints:")
  println("  staging:         https://stgn.ifed.jbf.app")
  println("  development:")
  println("    env:           STORAGE_TYPE=http STORAGE_HTTP_ENDPOINT=http://localhost:50003")
  println("    docker:        http://localhost:50004")
  println("    docker/auth:   http://localhost:50080")
  println("    local:         http://localhost:55004")
}

@OptIn(ExperimentalCli::class)
private fun createParser(): Pair<ArgParser, Lazy<Boolean?>> {
  val parser = ArgParser("ifed")
  val showVersion by parser.option(
    ArgType.Boolean,
    shortName = "v",
    fullName = "version",
    description = "Show version information"
  )
  parser.subcommands(New(), Status(), Wait(), Test(), Run(), View(), Upgrade())
  return parser to lazy { showVersion }
}

@OptIn(ExperimentalCli::class)
fun main(args: Array<String>) {
  try {
    checkForUpdate()
    val effectiveArgs = args.ifEmpty { arrayOf("--help") }
    val isHelp = effectiveArgs.contains("--help") || effectiveArgs.contains("-h")
    if (isHelp) {
      Runtime.getRuntime().addShutdownHook(Thread { printDriverEndpoints() })
    }
    val (parser, showVersion) = createParser()
    parser.parse(effectiveArgs)
    if (showVersion.value == true) {
      printVersion()
    }
  } catch (e: Exception) {
    System.err.println("\n\u001B[31mError: ${e.message}\u001B[0m")
    exitProcess(1)
  }
}

private fun getBuildTime(): String? {
  return try {
    val resource = object {}.javaClass.getResourceAsStream("/buildTime.txt")
    resource?.bufferedReader()?.use { reader ->
      val timestamp = reader.readText().trim().toLongOrNull() ?: return null
      val instant = Instant.ofEpochMilli(timestamp)
      val formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss z")
        .withZone(ZoneId.of("UTC"))
      formatter.format(instant)
    }
  } catch (_: Exception) {
    null
  }
}

private fun checkForUpdate() {
  try {
    val status = VersionChecker.checkSilently()
    if (status is VersionChecker.UpdateStatus.UpdateAvailable) {
      val yellow = "\u001B[33m"
      val reset = "\u001B[0m"
      println("\n${yellow}╔════════════════════════════════════════════════════════╗")
      println("║  New version available: ${status.newVersion.padEnd(30)} ║")
      println("║  Run 'ifed upgrade' to update                          ║")
      println("╚════════════════════════════════════════════════════════╝${reset}\n")
    }
  } catch (_: Exception) {
  }
}
