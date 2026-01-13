package org.jetbrains.ifed.tool

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.encoder.PatternLayoutEncoder
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.FileAppender
import ch.qos.logback.core.filter.Filter
import ch.qos.logback.core.spi.FilterReply
import org.jetbrains.ifed.agent.hive.parseAgents
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories

class SimulationEnvironment(
  agentsConfig: Path,
  private val runDir: Path,
  private val cleanup: Boolean
) : RunEnvironment {
  companion object {
    private val log = LoggerFactory.getLogger(Simulator::class.java)
  }

  private val workDir = Files.createDirectories(
    Path.of(
      System.getProperty("java.io.tmpdir"),
      "ifed-simulator-${System.currentTimeMillis()}"
    )
  )
  override val driver = Simulator(workDir, parseAgents(agentsConfig.toFile()))
  override val storageConfig: ArtifactStorageSpec = ArtifactStorageSpec.Fs(workDir)
  override val wait: Boolean = true

  private val fileAppender: FileAppender<ILoggingEvent>

  init {
    runDir.createDirectories()
    val logFile = runDir.resolve("simulation.log")
    log.info("Simulation logs: $logFile")

    val loggerContext = LoggerFactory.getILoggerFactory() as LoggerContext

    fileAppender = FileAppender<ILoggingEvent>().apply {
      context = loggerContext
      name = "SimulationFileAppender"
      file = logFile.toString()
      encoder = PatternLayoutEncoder().apply {
        context = loggerContext
        pattern = "%d{HH:mm:ss.SSS} [%thread] %-5level %logger{36} - %msg%n"
        start()
      }
      addFilter(object : Filter<ILoggingEvent>() {
        override fun decide(event: ILoggingEvent) = when {
          event.loggerName.startsWith("org.jetbrains.ifed")
            && event.level.isGreaterOrEqual(Level.DEBUG) -> FilterReply.ACCEPT

          event.level.isGreaterOrEqual(Level.WARN) -> FilterReply.ACCEPT
          else -> FilterReply.DENY
        }
      })
      start()
    }

    val rootLogger = loggerContext.getLogger("ROOT")
    rootLogger.addAppender(fileAppender)

    loggerContext.getLogger("org.jetbrains.ifed").level = Level.DEBUG

    rootLogger.iteratorForAppenders().forEach { appender ->
      if (appender.name == "STDOUT" || appender.name == "CONSOLE") {
        appender.addFilter(object : Filter<ILoggingEvent>() {
          override fun decide(event: ILoggingEvent) =
            if (event.loggerName.startsWith("org.jetbrains.ifed") && event.level.levelInt < Level.INFO.levelInt)
              FilterReply.DENY
            else
              FilterReply.NEUTRAL
        })
      }
    }
  }

  override fun start() {
    log.info("Start simulation with run ID: ${runDir.fileName}")
    log.info("Work directory: $workDir")
    driver.start()
  }

  override fun close() {
    driver.close()

    try {
      val loggerContext = LoggerFactory.getILoggerFactory() as LoggerContext
      val rootLogger = loggerContext.getLogger("ROOT")
      rootLogger.detachAppender(fileAppender)
      fileAppender.stop()
    } catch (e: Exception) {
      log.warn("Error closing log appender: ${e.message}")
    }

    if (cleanup) {
      workDir.toFile().deleteRecursively()
    } else {
      log.warn("Temporary files will not be deleted: $workDir")
    }
    log.info("Simulation logs saved to: ${runDir.resolve("simulation.log")}")
  }
}
