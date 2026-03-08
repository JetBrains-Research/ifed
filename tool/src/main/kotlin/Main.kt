package org.jetbrains.ifed.tool

import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.core.FileAppender
import kotlinx.cli.ArgParser
import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import org.slf4j.LoggerFactory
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
  parser.subcommands(New(), Status(), Wait(), Test(), Run(), View(), Upgrade(), Data())
  return parser to lazy { showVersion }
}

private val nestedHelp: List<(List<String>) -> Boolean> = listOf(
  Data::tryHelp,
)

private val log = LoggerFactory.getLogger("org.jetbrains.ifed.tool.Main")

@OptIn(ExperimentalCli::class)
fun main(args: Array<String>) {
  try {
    checkForUpdate()
    val effectiveArgs = args.ifEmpty { arrayOf("--help") }
    val argsList = effectiveArgs.toList()
    val isHelp = argsList.contains("--help") || argsList.contains("-h")
    if (isHelp && argsList.contains("run")) {
      Runtime.getRuntime().addShutdownHook(Thread { printDriverEndpoints() })
    }
    if (isHelp && nestedHelp.any { it(argsList) }) return
    val (parser, showVersion) = createParser()
    parser.parse(effectiveArgs)
    if (showVersion.value == true) {
      printVersion()
    }
  } catch (e: Exception) {
    log.error("Command failed", e)
    val brief = e.message?.lineSequence()?.firstOrNull() ?: e.toString()
    System.err.println("\n\u001B[31mError: $brief\u001B[0m")
    val logFile = (LoggerFactory.getILoggerFactory() as? LoggerContext)
      ?.getLogger("ROOT")
      ?.iteratorForAppenders()?.asSequence()
      ?.filterIsInstance<FileAppender<*>>()
      ?.firstOrNull()?.file

    System.err.println("See $logFile for more details")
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
