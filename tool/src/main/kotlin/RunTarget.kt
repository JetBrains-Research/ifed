package org.jetbrains.ifed.tool

import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.agent.hive.parseAgents
import org.jetbrains.ifed.driver.api.http.DriverApi
import org.jetbrains.ifed.driver.client.DriverClient
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path

/**
 * The resolved `ifed run` target: an endpoint to poll and cancel tasks against, plus optional
 * ownership of a local simulation that must be stopped last during shutdown.
 */
class RunTarget private constructor(
  val endpoint: String,
  private val driver: DriverApi,
  private val ownedSimulator: Simulator?,
  private val workDir: Path?,
) : AutoCloseable {
  companion object {
    private val log = LoggerFactory.getLogger(RunTarget::class.java)

    /** Connect to an existing deployment (alias-resolved, authenticated). */
    fun server(serverArg: String): RunTarget {
      val endpoint = resolveServer(serverArg)
      val driver = AuthenticatingDriver(DriverClient(endpoint))
      return RunTarget(EndpointIdentity.normalize(endpoint), driver, ownedSimulator = null, workDir = null)
    }

    /** Start and own a local simulation from a simulation.yaml. */
    fun simulate(simulationYaml: Path, port: Int = 0): RunTarget {
      require(Files.isRegularFile(simulationYaml)) { "simulation.yaml not found: $simulationYaml" }
      val workDir = Files.createTempDirectory("ifed-run-sim-")
      val agents = parseAgents(simulationYaml.toFile())
      val simulator = Simulator(workDir, agents)
      simulator.start()
      simulator.startHttpServer(port)
      val endpoint = "http://localhost:${simulator.resolvedPort}"
      log.info("Owned simulation started at {}", endpoint)
      return RunTarget(EndpointIdentity.normalize(endpoint), simulator, simulator, workDir)
    }
  }

  /** Best-effort cancellation of a reported task (force). */
  fun cancel(taskId: String, force: Boolean = false) {
    try {
      runBlocking { driver.abortTask(taskId, force) }
    } catch (e: Exception) {
      log.debug("cancel {} failed: {}", taskId, e.message)
    }
  }

  val ownsSimulation: Boolean get() = ownedSimulator != null

  /** Stop the owned simulation (if any) and clean up its work dir. No-op for a server target. */
  override fun close() {
    ownedSimulator?.let {
      try { it.close() } catch (e: Exception) { log.warn("stopping owned simulation failed: {}", e.message) }
    }
    workDir?.let { org.jetbrains.ifed.common.std.deleteRecursivelyNoFollow(it) }
  }
}
