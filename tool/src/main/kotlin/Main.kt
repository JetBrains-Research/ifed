package org.jetbrains.ifed.tool

import kotlinx.cli.ArgParser
import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private fun printVersion() {
  val version = getVersion()
  val buildTime = getBuildTime()
  println("Version: ${version ?: "unknown"}")
  println("Built: $buildTime")
}

@OptIn(ExperimentalCli::class)
fun main(args: Array<String>) {
  checkForUpdateSilently()
  val parser = ArgParser("ifed")
  val showVersion by parser.option(
    ArgType.Boolean,
    shortName = "v",
    fullName = "version",
    description = "Show version information"
  )

  parser.subcommands(New(), Status(), Wait(), Test(), Run(), View(), Upgrade())
  parser.parse(args.ifEmpty { arrayOf("--help") })
  if (showVersion == true) {
    printVersion()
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

private fun getVersion(): String? {
  return try {
    object {}.javaClass.getResourceAsStream("/version.txt")?.use {
      it.bufferedReader().readText().trim()
    }
  } catch (_: Exception) {
    null
  }
}

private fun checkForUpdateSilently() {
  try {
    val status = VersionChecker.checkSilently()
    if (status is VersionChecker.UpdateStatus.UpdateAvailable) {
      val yellow = "\u001B[33m"
      val reset = "\u001B[0m"
      println("\n${yellow}╔════════════════════════════════════════════════════════╗")
      println("║  New version available: ${status.newVersion.padEnd(30)} ║")
      println("║  Run 'ifed upgrade' to update                         ║")
      println("╚════════════════════════════════════════════════════════╝${reset}\n")
    }
  } catch (_: Exception) {
  }
}
