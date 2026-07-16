package org.jetbrains.ifed.tool

import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.core.FileAppender
import kotlinx.cli.ArgParser
import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand
import org.jetbrains.ifed.common.std.resourceOrNull
import org.slf4j.LoggerFactory
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.system.exitProcess

private fun printVersion() {
  val version = VersionChecker.getCurrentVersion()
  val buildTime = getBuildTime()
  val channel = VersionChecker.getChannel()
  // Bundled pytorch bridge build id — what `task run` auto-pins and `browse --engine pytorch:<id>` matches.
  val bridge = resourceOrNull(object {}.javaClass.classLoader, "bridge-version.txt")
  println("Version: $version")
  println("Channel: $channel")
  println("Built: $buildTime")
  println("Engines:")
  println("  ${bridge?.let { "pytorch:$it" } ?: "pytorch"}")
  println("  kotlin")
}

@OptIn(ExperimentalCli::class)
private fun createParser(): Pair<ArgParser, Lazy<Boolean?>> {
  val parser = ArgParser("ifed")
  val showInfo by parser.option(
    ArgType.Boolean,
    fullName = "info",
    description = "Show tool information"
  )
  parser.subcommands(*mainSubcommands().toTypedArray())
  return parser to lazy { showInfo }
}

@OptIn(ExperimentalCli::class)
internal fun mainSubcommands(): List<Subcommand> = listOf(
  TaskCmd(), RunCliCmd(), UpgradeCmd(), DataCmd(), ServerCmd(), AgentCmd(), BrowseCmd()
)

private val nestedHelp: List<(List<String>) -> Unit> = listOf(
  TaskCmd::tryHelp,
  DataCmd::tryHelp,
)

private val log = LoggerFactory.getLogger("org.jetbrains.ifed.tool.Main")

@OptIn(ExperimentalCli::class)
fun run(args: Array<String>) {
  // Skip the "new version available" banner when the user is already running
  // upgrade — printing it there is noise.
  if (args.firstOrNull() != "upgrade") checkForUpdate()
  val effectiveArgs = args.ifEmpty { arrayOf("--help") }
  if (effectiveArgs.firstOrNull() == "completions") {
    Completions.run(effectiveArgs.drop(1))
    return
  }
  val argsList = effectiveArgs.toList()
  // `ifed run [flags] <script> [script-args]` forwards everything after the script, a grammar
  // that kotlinx.cli does not model, so it is dispatched before the parser (like `completions`).
  if (argsList.firstOrNull() == "run") {
    throw CliExit(RunCmd.execute(argsList.drop(1)))
  }
  nestedHelp.forEach { it(argsList) }
  val (parser, showInfo) = createParser()
  parser.parse(effectiveArgs)
  if (showInfo.value == true) {
    printVersion()
  }
}

@OptIn(ExperimentalCli::class)
fun main(args: Array<String>) {
  try {
    run(args)
  } catch (e: CliExit) {
    exitProcess(e.code)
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
      val channel = VersionChecker.getChannel()
      val channelFlag = if (channel != VersionChecker.DEFAULT_CHANNEL) " -c $channel" else ""
      println("\n${yellow}╔════════════════════════════════════════════════════════╗")
      println("║  New version available: ${status.newVersion.padEnd(30)} ║")
      println("║  Run 'ifed upgrade${channelFlag}' to update${" ".repeat(25 - channelFlag.length)} ║")
      println("╚════════════════════════════════════════════════════════╝${reset}\n")
    }
  } catch (_: Exception) {
  }
}
