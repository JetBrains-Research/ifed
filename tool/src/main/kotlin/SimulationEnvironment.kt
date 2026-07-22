package org.jetbrains.ifed.tool

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.LoggerContext
import io.temporal.client.WorkflowNotFoundException
import org.jetbrains.ifed.agent.hive.parseAgents
import org.jetbrains.ifed.common.std.deleteRecursivelyNoFollow
import org.jetbrains.ifed.driver.api.http.FederatedTaskStatus
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path

class SimulationEnvironment(
  agentsConfig: Path,
  private val runDir: Path,
  private val cleanup: Boolean,
  private val output: String?,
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

  private val simulator = Simulator(workDir, parseAgents(agentsConfig.toFile()))
  override val driver = simulator
  override val executor = simulator
  override val wait: Boolean = true
  override val name = "simulator"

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

  override suspend fun findTask(taskId: String): FederatedTaskStatus? = try {
    driver.getTaskStatus(taskId)
  } catch (e: WorkflowNotFoundException) {
    null
  }

  override fun close() {
    driver.close()

    if (cleanup) {
      deleteRecursivelyNoFollow(workDir)
    } else {
      println("Temporary files preserved: $workDir")
    }

    output?.let { println("Result: $it") }
  }
}
