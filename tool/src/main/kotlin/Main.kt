package org.jetbrains.ifed.tool

import kotlinx.cli.ArgParser
import kotlinx.cli.ExperimentalCli
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@OptIn(ExperimentalCli::class)
fun main(args: Array<String>) {
  if (args.isEmpty() || args.contains("--help") || args.contains("-h")) {
    val buildTime = getBuildTime()
    if (buildTime != null) {
      println("ifed - Federated Compute Tool")
      println("Build time: $buildTime")
      println()
    }
  }

  val parser = ArgParser("ifed")
  parser.subcommands(New(), Start(), Status(), Wait(), Test(), Run())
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
