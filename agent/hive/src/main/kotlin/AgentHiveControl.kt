package org.jetbrains.ifed.agent.hive

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import kotlinx.coroutines.*
import org.jetbrains.ifed.agent.core.*
import org.jetbrains.ifed.assigner.api.http.AssignerApi
import org.jetbrains.ifed.assigner.client.AssignerClient
import org.jetbrains.ifed.dataset.api.DatasetRecord
import org.jetbrains.ifed.dataset.api.RetentionPolicy
import org.jetbrains.ifed.dataset.chronicleQueue.ChronicleQueueDatasetStorage
import org.jetbrains.ifed.dataset.chronicleQueue.ChronicleQueueDatasetStorageContext
import org.jetbrains.ifed.population.Version
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.io.File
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

fun parseAgents(yamlFile: File): List<AgentConfig> {
  val parser = ObjectMapper(YAMLFactory())
    .registerKotlinModule()
    .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, true)

  val spec = parser.readValue(
    yamlFile,
    parser.typeFactory.constructCollectionType(List::class.java, AgentYamlSpec::class.java)
  ) as List<AgentYamlSpec>

  return spec.map { spec ->
    val version = spec.version ?: "1.0.0"
    val population = spec.population ?: "/"
    val datasets = spec.datasets?.associate { dataset ->
      val hasData = dataset.data != null
      val hasDataRef = dataset.dataRef != null

      if (hasData && hasDataRef) {
        error("Dataset '${dataset.name}' in ${yamlFile.path}: both 'data' and 'dataRef' are specified, only one is allowed")
      }
      if (!hasData && !hasDataRef) {
        error("Dataset '${dataset.name}' in ${yamlFile.path}: either 'data' or 'dataRef' must be specified")
      }

      dataset.name to (dataset.data?.asSequence() ?: emptySequence())
    } ?: emptyMap()

    AgentConfig(version, population, datasets)
  }
}

class AgentHiveControl {
  companion object {
    val log: Logger = LoggerFactory.getLogger(AgentHiveControl::class.java)
  }

  val cancelWait = CompletableDeferred<Unit>()
  val runningJobs = mutableListOf<Job>()
  val scope = CoroutineScope(Dispatchers.Default)

  val parser: ObjectMapper = ObjectMapper(YAMLFactory())
    .registerKotlinModule()
    .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, true)

  suspend fun downloadBinary(version: String, target: Path) {
    val fetchCtx = AgentFetchContext(
      version = version,
      checksum = emptyMap(),
      validateChecksum = false,
      repoUrl = "https://packages.jetbrains.team/files/p/fed/fedor/agent",
      target = target.toAbsolutePath(),
    )

    val agentFile = AgentFetcherV1(fetchCtx).fetch()
    log.info("Agent binary fetched: $agentFile")
  }

  fun prepareRuntimesV1(
    serverEndpoint: String,
    populationDir: Path,
    agentPath: Path,
    sslCertificate: String? = null,
    apiKey: String? = null,
    tmpDir: Path,
  ): List<AgentRuntime> {
    return agentsFrom(populationDir).map {
      val populationName = populationDir.relativize(it).parent.toString()
      Pair(populationName, it)
    }.flatMap { (populationName, populationDir) ->
      Files.newDirectoryStream(populationDir).use { agentDirs ->
        agentDirs
          .filter { Files.isDirectory(it) }
          .map { Pair(populationName, it) }
      }
    }.map { (populationName, agentDir) ->
      val writeDir = tmpDir.resolve(populationName).resolve(agentDir.fileName)
      val baseDir = writeDir.resolve("base").also { Files.createDirectories(it) }
      val cacheDir = writeDir.resolve("cache").also { Files.createDirectories(it) }
      val appDir = agentDir.resolve("apps").also { require(Files.exists(it) && Files.isDirectory(it)) }
      val version = agentDir.resolve("version").toFile().readText().trim().also { require(it.isNotEmpty()) }
      createAgentRuntimeV1(
        agentPath, populationName, version, appDir, serverEndpoint, sslCertificate,
        apiKey, baseDir, cacheDir
      )
    }
  }

  suspend fun prepareRuntimesV2(serverEndpoint: String, agentsDir: Path, tmpDir: Path) = withContext(Dispatchers.IO) {
    Files.walk(agentsDir).filter {
      it.isRegularFile() && it.extension == "yaml"
    }.toList()
  }.flatMap { configPath ->
    val agentConfigs = parseAgents(configPath.toFile())

    agentConfigs.mapIndexed { index, config ->
      val cacheDir = tmpDir
        .resolve(config.population)
        .resolve("${configPath.fileName.nameWithoutExtension}-$index")
        .resolve("cache")
      createAgentRuntimeV2(config, serverEndpoint, cacheDir)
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

  private fun agentsFrom(baseDir: Path): List<Path> {
    if (!Files.exists(baseDir) || !Files.isDirectory(baseDir)) {
      return emptyList()
    }

    val agents = if (baseDir.fileName.toString() == "agents") listOf(baseDir) else emptyList()
    val rest = Files.newDirectoryStream(baseDir).use { children ->
      children.asSequence()
        .filter { Files.isDirectory(it) }
        .flatMap { agentsFrom(it) }
        .toList()
    }

    return agents + rest
  }

  private fun createAppDatasets(appDir: Path): List<AppDatasetDir> {
    val appDatasets = mutableListOf<AppDatasetDir>()
    Files.newDirectoryStream(appDir).use { appDirs ->
      appDirs.forEach { appDir -> appDatasets.add(AppDatasetDir(appDir.fileName.toString(), appDir)) }
    }

    return appDatasets
  }

  private fun createAgentRuntimeV1(
    agentPath: Path,
    populationName: String,
    version: String,
    appDir: Path,
    serverEndpoint: String,
    sslCertificate: String?,
    apiKey: String?,
    baseDir: Path,
    cacheDir: Path
  ): AgentRuntime {
    val ctx = AgentRuntimeContext(
      agentExe = agentPath,
      appDatasetDirs = createAppDatasets(appDir),
      serverEndpoint = serverEndpoint,
      serverSslCertificate = sslCertificate ?: "",
      serverApiKey = apiKey ?: "",
      population = populationName,
      buildNumber = version,
      checksum = "",
      rounds = null,
      checksumValidation = false,
      baseDir = baseDir,
      cacheDir = cacheDir,
      logLevel = 0,
    )

    log.debug("Agent context: {}", ctx)
    return AgentRuntimeV1(ctx)
  }

  suspend fun createAgentRuntimeV2(
    config: AgentConfig,
    assigner: AssignerApi,
    cacheDir: Path
  ): AgentRuntime {
    val appDir = cacheDir.resolve("apps")
    val datasets = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(appDir, 100))
    config.datasets.forEach { (name, value) ->
      datasets.openToWrite(name, RetentionPolicy()).use { writer ->
        value.forEach { writer.write(DatasetRecord(it)) }
      }
    }

    val executor = TaskExecutor(cacheDir.resolve("executor"), datasets)
    val history = ChronicleQueueTaskHistory(cacheDir.resolve("history"))
    val supervisor = SystemLoadDetectorNoOp()
    val ctx = AgentRuntimeV2Context(
      population = config.population,
      version = Version.parse(config.version),
      retryDelay = Duration.ofSeconds(10)
    )
    return AgentRuntimeV2(ctx, assigner, executor, history, datasets, supervisor)
  }

  private suspend fun createAgentRuntimeV2(
    config: AgentConfig,
    serverEndpoint: String,
    cacheDir: Path
  ): AgentRuntime {
    val assigner = AssignerClient(serverEndpoint)
    return createAgentRuntimeV2(config, assigner, cacheDir)
  }
}
