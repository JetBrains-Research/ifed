package org.jetbrains.ifed.agent.hive

import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.agent.api.AgentApi
import org.jetbrains.ifed.artifactStorage.factory.parseStorageFromEnv
import org.jetbrains.ifed.common.server.startTelemetryServer
import org.jetbrains.ifed.common.std.requireEnv
import org.jetbrains.ifed.common.telemetry.AppTelemetry
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.io.path.deleteIfExists

@OptIn(ExperimentalCli::class)
class Start : Subcommand("start", "Start agents") {
  companion object {
    /** File the readiness probe checks. Present iff every agent has both engines available. */
    val READY_MARKER: Path = Path.of("/tmp/agent-hive-engines-ready")
  }

  val log: Logger = LoggerFactory.getLogger(Start::class.java)
  val manager = AgentHiveControl()

  @OptIn(ExperimentalAtomicApi::class)
  override fun execute() {
    READY_MARKER.deleteIfExists()
    val appTelemetry = AppTelemetry("agent-hive")
    val metricsPortRaw = System.getenv("IFED_TELEMETRY_PORT")
    if (metricsPortRaw != null) {
      val port = metricsPortRaw.toIntOrNull()
      if (port == null) {
        log.warn("IFED_TELEMETRY_PORT is set but not a valid integer: '$metricsPortRaw'; metrics endpoint disabled")
      } else {
        startTelemetryServer(port, appTelemetry)
        log.info("Metrics endpoint on :$port/metrics")
      }
    }
    val agentLimit = System.getenv("IFED_AGENT_LIMIT")?.toInt() ?: Int.MAX_VALUE
    // Optional shard index: explicit override, else the StatefulSet pod ordinal; absent => unsharded.
    val shardIndex: Int? = System.getenv("IFED_SHARD_INDEX")?.toIntOrNull()
      ?: System.getenv("POD_NAME")?.substringAfterLast('-')?.toIntOrNull()
    require(shardIndex == null || shardIndex >= 0) { "shardIndex must be >= 0, got $shardIndex" }
    log.info("Agent hive shardIndex=${shardIndex ?: "none"}")
    val agents = runBlocking {
      manager.prepareRuntimes(
        serverEndpoint = requireEnv("IFED_SERVER_ENDPOINT"),
        tmpDir = Path.of(System.getProperty("java.io.tmpdir")),
        storageOverride = parseStorageFromEnv(),
        accessToken = System.getenv("IFED_ACCESS_TOKEN"),
        shardIndex = shardIndex,
        configPath = System.getenv("IFED_HIVE_CONFIG")?.takeIf { it.isNotBlank() }?.let(Path::of),
      )
    }.take(agentLimit)

    Runtime.getRuntime().addShutdownHook(Thread {
      log.info("Shutting down agent hive")
      READY_MARKER.deleteIfExists()
      manager.stop()
    })

    runBlocking {
      manager.runAll(agents)
      val readiness = launch { awaitReadiness(agents) }
      try {
        manager.wait()
      } finally {
        readiness.cancelAndJoin()
        READY_MARKER.deleteIfExists()
      }
    }
  }

  internal suspend fun awaitReadiness(agents: List<AgentApi>, marker: Path = READY_MARKER, pollMillis: Long = 1000) {
    require(pollMillis > 0)
    if (agents.isEmpty()) {
      log.warn("No agents created — leaving readiness marker absent")
      return
    }
    val required = setOf(ExecutionEngineType.KOTLIN, ExecutionEngineType.PYTORCH)
    var previousMissing: List<String>? = null
    while (true) {
      val notReady = agents.withIndex().mapNotNull { (i, a) ->
        val missing = required - a.status().engines
        if (missing.isNotEmpty()) "agent[$i] missing=${missing.joinToString(",")}" else null
      }
      if (notReady.isEmpty()) break
      if (notReady != previousMissing) {
        log.warn("Waiting for agent engines: {}", notReady.joinToString("; "))
        previousMissing = notReady
      }
      delay(pollMillis)
    }
    Files.writeString(marker, "ok\n")
    log.info("All ${agents.size} agents have kotlin+pytorch ready; touched $marker")
  }
}
