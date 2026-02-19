package org.jetbrains.ifed.agent.hive

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import kotlinx.coroutines.*
import org.jetbrains.ifed.agent.core.*
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.assigner.api.http.AssignerApi
import org.jetbrains.ifed.assigner.client.AssignerClient
import org.jetbrains.ifed.dataset.api.DatasetRecord
import org.jetbrains.ifed.dataset.api.RetentionPolicy
import org.jetbrains.ifed.dataset.chronicleQueue.ChronicleQueueDatasetStorage
import org.jetbrains.ifed.dataset.chronicleQueue.ChronicleQueueDatasetStorageContext
import org.jetbrains.ifed.engine.factory.sandbox.agent.SandboxAgentEngineConfig
import org.jetbrains.ifed.engine.factory.sandbox.agent.SandboxAgentEngineFactory
import org.jetbrains.ifed.engine.sandbox.isolation.api.IsolationConfig
import org.jetbrains.ifed.engine.sandbox.pool.WorkerPoolConfig
import org.jetbrains.ifed.population.Version
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path

import java.time.Duration
import kotlin.io.path.extension
import kotlin.io.path.isRegularFile
import kotlin.io.path.nameWithoutExtension

data class DatasetYamlSpec(
  val name: String,
  val data: List<Map<String, Any>>?,
  val dataRef: String?
)

data class AgentYamlSpec(
  val datasets: List<DatasetYamlSpec>?,
  val version: String?,
  val population: String?
)

fun parseAgents(yamlStream: InputStream): List<AgentConfig> {
  val parser = ObjectMapper(YAMLFactory())
    .registerKotlinModule()
    .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, true)

  val spec = parser.readValue(
    yamlStream,
    parser.typeFactory.constructCollectionType(List::class.java, AgentYamlSpec::class.java)
  ) as List<AgentYamlSpec>

  return spec.map { spec ->
    val version = spec.version ?: "1.0.0"
    val population = spec.population ?: "/"
    val datasets = spec.datasets?.associate { dataset ->
      val hasData = dataset.data != null
      val hasDataRef = dataset.dataRef != null

      if (hasData && hasDataRef) {
        error("Dataset '${dataset.name}': both 'data' and 'dataRef' are specified, only one is allowed")
      }
      if (!hasData && !hasDataRef) {
        error("Dataset '${dataset.name}': either 'data' or 'dataRef' must be specified")
      }

      dataset.name to (dataset.data?.asSequence() ?: emptySequence())
    } ?: emptyMap()

    AgentConfig(version, population, datasets)
  }
}

fun parseAgents(yamlFile: File): List<AgentConfig> {
  return yamlFile.inputStream().use { stream ->
    parseAgents(stream)
  }
}

class AgentHiveControl {
  companion object {
    val log: Logger = LoggerFactory.getLogger(AgentHiveControl::class.java)

    /**
     * Creates the appropriate SystemLoadDetector based on System properties or environment variables.
     * Returns NoOp detector if no scheduler config is set (default for dev/docker).
     * Returns CpuAwareSystemLoadDetector if any scheduler config is present.
     */
    private fun createSystemLoadDetector(): SystemLoadDetector {
      val hasSchedulerConfig = System.getProperty("scheduler.idle.cpu.threshold.perc") != null ||
        System.getProperty("scheduler.busy.cpu.threshold.perc") != null ||
        System.getenv("SCHEDULER_IDLE_CPU_THRESHOLD_PERC") != null ||
        System.getenv("SCHEDULER_BUSY_CPU_THRESHOLD_PERC") != null

      return if (hasSchedulerConfig) {
        log.info("CPU-aware scheduler enabled")
        CpuAwareSystemLoadDetector()
      } else {
        log.info("Using NoOp scheduler (CPU-aware scheduling disabled)")
        SystemLoadDetectorNoOp()
      }
    }
  }

  val cancelWait = CompletableDeferred<Unit>()
  val runningJobs = mutableListOf<Job>()
  val scope = CoroutineScope(Dispatchers.Default)

  suspend fun prepareRuntimes(
    serverEndpoint: String,
    tmpDir: Path,
    storageOverride: ArtifactStorageSpec? = null
  ) = withContext(Dispatchers.IO) {
    val resourceStream = AgentHiveControl::class.java.getResourceAsStream("/agents.yaml")
      ?: error("agents.yaml not found in resources")

    val agentConfigs = resourceStream.use { stream ->
      parseAgents(stream)
    }

    agentConfigs.mapIndexed { index, config ->
      val cacheDir = tmpDir
        .resolve(config.population)
        .resolve("agents-$index")
        .resolve("cache")
      createAgentRuntime(config, serverEndpoint, cacheDir, storageOverride)
    }
  }.toList()

  suspend fun prepareRuntimes(
    serverEndpoint: String,
    agentsDir: Path,
    tmpDir: Path,
    storageOverride: ArtifactStorageSpec? = null
  ) = withContext(Dispatchers.IO) {
    Files.walk(agentsDir).filter {
      it.isRegularFile() && it.extension == "yaml"
    }.toList()
  }.flatMap { configPath ->
    val agentConfigs = configPath.toFile().inputStream().use { stream ->
      parseAgents(stream)
    }

    agentConfigs.mapIndexed { index, config ->
      val cacheDir = tmpDir
        .resolve(config.population)
        .resolve("${configPath.fileName.nameWithoutExtension}-$index")
        .resolve("cache")
      createAgentRuntime(config, serverEndpoint, cacheDir, storageOverride)
    }
  }.toList()

  fun runAll(agents: List<AgentRuntime>) {
    log.info("Agent hive contains ${agents.size} agents")
    agents.forEach { agent ->
      runningJobs.add(scope.launch {
        agent.start()
        var status = agent.status()
        while (status.alive && cancelWait.isActive) {
          delay(1000)
          status = agent.status()
        }

        agent.stop()
      })
    }
  }

  fun stop() {
    cancelWait.complete(Unit)
  }

  suspend fun wait() {
    runningJobs.joinAll()
  }

  suspend fun createAgentRuntime(
    config: AgentConfig,
    assigner: AssignerApi,
    cacheDir: Path,
    storageOverride: ArtifactStorageSpec? = null
  ): AgentRuntime {
    val appDir = cacheDir.resolve("apps")
    val datasets = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(appDir, 100))
    config.datasets.forEach { (name, value) ->
      datasets.openToWrite(name, RetentionPolicy()).use { writer ->
        value.forEach { writer.write(DatasetRecord(it)) }
      }
    }

    val engineConfig = SandboxAgentEngineConfig(
      datasetDir = appDir.toString(),
      pool = WorkerPoolConfig(
        workerCount = 1,
        idleTimeout = Duration.ofMinutes(10),
      ),
      isolation = IsolationConfig(
        memoryLimitMb = 512,
        cpuLimit = 1,
        readablePaths = listOf(appDir),
      ),
    )

    val engines = SandboxAgentEngineFactory(engineConfig)
    val executor = TaskExecutor(cacheDir.resolve("executor"), engines, storageOverride)
    val history = ChronicleQueueTaskHistory(cacheDir.resolve("history"))
    val supervisor = createSystemLoadDetector()
    val ctx = AgentRuntimeContext(
      population = config.population,
      version = Version.parse(config.version),
      retryDelay = Duration.ofSeconds(1),
      storageOverride = storageOverride
    )
    return AgentRuntime(ctx, assigner, executor, history, datasets, supervisor)
  }

  private suspend fun createAgentRuntime(
    config: AgentConfig,
    serverEndpoint: String,
    cacheDir: Path,
    storageOverride: ArtifactStorageSpec? = null
  ): AgentRuntime {
    val assigner = AssignerClient(serverEndpoint)
    return createAgentRuntime(config, assigner, cacheDir, storageOverride)
  }

}
