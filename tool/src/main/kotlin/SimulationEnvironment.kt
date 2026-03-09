package org.jetbrains.ifed.tool

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.LoggerContext
import org.jetbrains.ifed.agent.hive.parseAgents
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path

class SimulationEnvironment(
  agentsConfig: Path,
  private val runDir: Path,
  private val cleanup: Boolean,
  private val output: String?,
  depsStorage: ArtifactStorageSpec? = null,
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
  override val driver = Simulator(workDir, parseAgents(agentsConfig.toFile()), depsStorage)
  override val wait: Boolean = true

  init {
    (LoggerFactory.getILoggerFactory() as LoggerContext)
      .getLogger("org.jetbrains.ifed").level = Level.DEBUG
  }

  override fun start() {
    log.info("Start simulation with run ID: ${runDir.fileName}")
    log.info("Work directory: $workDir")
    System.setProperty("SIMULATION_MODE", "true")
    driver.start()
  }

  override fun close() {
    driver.close()

    if (cleanup) {
      workDir.toFile().deleteRecursively()
    } else {
      println("Temporary files preserved: $workDir")
    }

    println("Logs: ${runDir.resolve("ifed.log")}")
    output?.let { println("Result: $it") }
  }
}
