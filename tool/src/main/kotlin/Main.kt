package org.jetbrains.ifed.tool

import kotlinx.cli.ArgParser
import kotlinx.cli.ExperimentalCli
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@OptIn(ExperimentalCli::class)
fun main(args: Array<String>) {
  // Check for updates silently (once per hour)
  if (!args.contains("upgrade") && !args.contains("--help") && !args.contains("-h") && args.isNotEmpty()) {
    checkForUpdateSilently()
  }

  if (args.isEmpty() || args.contains("--help") || args.contains("-h")) {
    val buildTime = getBuildTime()
    val version = getVersion()
    println("ifed - Federated Compute Tool")
    println("Version: ${version ?: "unknown"}")
    println("Built: $buildTime")
    println()
  }

  val parser = ArgParser("ifed")
  parser.subcommands(New(), Status(), Wait(), Test(), Run(), View(), Upgrade())
  parser.parse(args.ifEmpty { arrayOf("--help") })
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
