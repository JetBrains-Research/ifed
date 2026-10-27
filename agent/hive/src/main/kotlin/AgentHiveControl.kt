package org.jetbrains.ifed.agent.hive

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import com.sun.management.OperatingSystemMXBean
import kotlinx.coroutines.*
import org.jetbrains.ifed.agent.api.AgentApi
import org.jetbrains.ifed.agent.factory.AgentConfig
import org.jetbrains.ifed.agent.factory.AgentFactory
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.assigner.api.http.AssignerAgentApi
import org.jetbrains.ifed.dataset.api.DatasetIdentity
import org.jetbrains.ifed.dataset.api.DatasetMetadata
import org.jetbrains.ifed.dataset.chronicleQueue.ChronicleQueueDatasetStorage
import org.jetbrains.ifed.dataset.chronicleQueue.ChronicleQueueDatasetStorageContext
import org.jetbrains.ifed.dataset.chronicleQueue.load
import org.jetbrains.ifed.dataset.common.DatasetYamlSpec
import org.jetbrains.ifed.dataset.common.canonicalTypeName
import org.jetbrains.ifed.dataset.common.shortTypeName
import org.jetbrains.ifed.population.Version
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.io.File
import java.io.InputStream
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.extension
import kotlin.io.path.isRegularFile
import kotlin.io.path.nameWithoutExtension

data class AgentYamlSpec(
  val datasets: List<DatasetYamlSpec>?,
  val version: String?,
  val population: String?,
  val instances: Int? = null,
  val split: Boolean? = null,
  val shard: List<Int>? = null,
)

private val log: Logger = LoggerFactory.getLogger(AgentHiveControl::class.java)

/** Anchor for relative dataset paths when the config has no backing file (CLI, in-memory, jar resource). */
private fun cwd(): Path = Path.of("").toAbsolutePath()

data class ResolvedDataset(
  val schema: Map<String, String>,
  val records: List<Map<String, Any>>,
)

/**
 * Resolves dataset records from the appropriate source (values, path, or url).
 * Returns a [ResolvedDataset] with schema (explicit or inferred) and record maps.
 */
fun resolveDatasetRecords(dataset: DatasetYamlSpec, baseDir: Path = cwd()): ResolvedDataset {
  val hasValues = dataset.values != null
  val hasPath = dataset.path != null
  val hasUrl = dataset.url != null

  val sourceCount = listOf(hasValues, hasPath, hasUrl).count { it }
  if (sourceCount == 0) {
    error("Dataset '${dataset.name}': one of 'values', 'path', or 'url' must be specified")
  }
  if (sourceCount > 1) {
    error("Dataset '${dataset.name}': only one of 'values', 'path', or 'url' may be specified")
  }

  return when {
    hasValues -> {
      require(dataset.schema.isNotEmpty()) { "Dataset '${dataset.name}': schema required when using 'values'" }
      ResolvedDataset(dataset.schema, dataset.values!!)
    }

    hasPath -> {
      val raw = Path.of(dataset.path!!)
      val path = if (raw.isAbsolute) raw else baseDir.resolve(raw)
      val format = dataset.format ?: inferFormat(dataset.path!!)
      ?: error("Dataset '${dataset.name}': 'format' is required when using 'path' (supported: safetensors, parquet, ifed)")
      val schema = dataset.schema.ifEmpty { inferSchemaFromPath(dataset.name, path, format) }
      val records = readFromPath(dataset.name, path, format, schema, dataset.limit)
      ResolvedDataset(schema, records)
    }

    hasUrl -> {
      val cachedPath = DatasetDownloader.downloadDataset(dataset.url!!)
      val format = dataset.format ?: inferFormat(dataset.url!!)
      ?: error("Dataset '${dataset.name}': 'format' is required when using 'url' (supported: safetensors, parquet, ifed)")
      val schema = dataset.schema.ifEmpty { inferSchemaFromPath(dataset.name, cachedPath, format) }
      val records = readFromPath(dataset.name, cachedPath, format, schema, dataset.limit)
      ResolvedDataset(schema, records)
    }

    else -> error("Unreachable")
  }
}

fun inferSchemaFromPath(datasetName: String, path: Path, format: String): Map<String, String> {
  return when (format) {
    "parquet" -> ParquetReader.inferSchema(path)
    "safetensors" -> SafetensorsReader.inferSchema(path)
    "ifed" -> inferIfedSchema(path, datasetName)
    else -> error("Dataset '$datasetName': cannot infer schema for format '$format'")
  }
}

fun inferIfedSchema(path: Path, datasetName: String): Map<String, String> {
  val datasetDir = path.resolve(datasetName)
  require(Files.isDirectory(datasetDir)) { "Dataset directory not found: $datasetDir" }
  val versionDir = Files.list(datasetDir).use { stream ->
    stream.filter { Files.isDirectory(it) }.findFirst().orElse(null)
  } ?: error("No version directory found in $datasetDir")
  val metaPath = versionDir.resolve(".meta")
  require(Files.exists(metaPath)) { "Metadata file not found: $metaPath" }
  val metadata = DatasetMetadata.load(metaPath)
  return metadata.fields.mapValues { (_, v) -> shortTypeName(v) }
}

fun inferFormat(pathOrUrl: String): String? {
  val cleaned = pathOrUrl.substringBefore('?').substringBefore('#')
  return when {
    cleaned.endsWith(".safetensors") -> "safetensors"
    cleaned.endsWith(".parquet") -> "parquet"
    // If the path has no recognized file extension, default to ifed format.
    // This covers dataRef (mapped to path via @JsonAlias) since ifed datasets are directories.
    !cleaned.substringAfterLast('/').contains('.') -> "ifed"
    else -> null
  }
}

fun readFromPath(
  datasetName: String,
  path: Path,
  format: String,
  schema: Map<String, String>,
  limit: Int? = null,
): List<Map<String, Any>> {
  return when (format) {
    "safetensors" -> SafetensorsReader.readAsRecords(path).let {
      if (limit != null) it.take(limit).toList() else it.toList()
    }

    "parquet" -> ParquetReader.readAsRecords(path, limit)
    "ifed" -> {
      // Read from Chronicle Queue dataset stored at the given path.
      // The path should point to a Chronicle Queue directory (dataset root),
      // with structure: <path>/<dataset-name>/<version>/
      val canonicalSchema = schema.mapValues { (_, v) -> canonicalTypeName(v) }
      val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(path))
      storage.use {
        val reader = it.openToRead(DatasetIdentity.of(datasetName, canonicalSchema))
        reader.use { r ->
          runBlocking {
            r.iterate().map { record ->
              @Suppress("UNCHECKED_CAST")
              record.fields.filterValues { v -> v != null } as Map<String, Any>
            }.toList()
          }
        }
      }
    }

    else -> error("Dataset '${datasetName}': unsupported format '$format' (supported: safetensors, parquet, ifed)")
  }
}

fun parseAgents(
  yamlStream: InputStream,
  baseDir: Path = cwd(),
  shardIndex: Int? = null,
): List<HiveAgentConfig> {
  require(shardIndex == null || shardIndex >= 0) { "shardIndex must be >= 0, got: $shardIndex" }

  val parser = ObjectMapper(YAMLFactory())
    .registerKotlinModule()
    .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, true)
    .configure(DeserializationFeature.ACCEPT_SINGLE_VALUE_AS_ARRAY, true)

  val spec = parser.readValue(
    yamlStream,
    parser.typeFactory.constructCollectionType(List::class.java, AgentYamlSpec::class.java)
  ) as List<AgentYamlSpec>

  // Unkeyed entries run on every pod; a keyed entry runs only on a pod whose shardIndex it lists.
  val sharded = spec.filter { agentSpec ->
    val pins = agentSpec.shard
    pins == null || (shardIndex != null && shardIndex in pins)
  }

  return sharded.flatMap { agentSpec ->
    val version = agentSpec.version ?: "1.0.0"
    val population = agentSpec.population ?: "/"
    val instanceCount = agentSpec.instances ?: 1
    val shouldSplit = agentSpec.split ?: false
    require(instanceCount >= 1) { "instances must be >= 1, got: $instanceCount" }
    val datasets = agentSpec.datasets?.map { dataset ->
      val resolved = resolveDatasetRecords(dataset, baseDir)
      HiveDatasetConfig(
        name = dataset.name,
        schema = resolved.schema,
        records = resolved.records,
      )
    } ?: emptyList()

    if (instanceCount == 1) {
      listOf(HiveAgentConfig(version, population, datasets))
    } else {
      (0 until instanceCount).map { i ->
        val instanceDatasets = if (shouldSplit) {
          datasets.map { ds ->
            val total = ds.records.size
            val start = i * total / instanceCount
            val end = (i + 1) * total / instanceCount
            ds.copy(records = ds.records.subList(start, end))
          }
        } else {
          datasets
        }
        HiveAgentConfig(version, population, instanceDatasets)
      }
    }
  }
}

fun parseAgents(yamlFile: File): List<HiveAgentConfig> {
  return yamlFile.inputStream().use { stream ->
    parseAgents(stream, yamlFile.absoluteFile.parentFile?.toPath() ?: cwd())
  }
}

class AgentHiveControl {
  companion object {
    val log: Logger = LoggerFactory.getLogger(AgentHiveControl::class.java)
    private const val FALLBACK_MEMORY_MB = 1024
    private const val MIN_MEMORY_MB = 512

    // todo: move it to agent factory and set memory in percents
    fun availableMemoryMb(): Int {
      return try {
        val osBean = ManagementFactory.getOperatingSystemMXBean() as OperatingSystemMXBean
        val halfMemoryMb = (osBean.totalMemorySize / 2 / (1024 * 1024)).toInt()
        maxOf(halfMemoryMb, MIN_MEMORY_MB)
      } catch (e: Exception) {
        log.warn("Failed to detect system memory, using fallback ${FALLBACK_MEMORY_MB}MB", e)
        FALLBACK_MEMORY_MB
      }
    }
  }

  private val cancelWait = CompletableDeferred<Unit>()
  private val runningJobs = mutableListOf<Job>()
  private val scope = CoroutineScope(Dispatchers.Default)

  suspend fun prepareRuntimes(
    serverEndpoint: String,
    tmpDir: Path,
    storageOverride: ArtifactStorageSpec? = null,
    accessToken: String? = null,
    shardIndex: Int? = null,
    configPath: Path? = null,
  ) =
    withContext(Dispatchers.IO) {
      val agentConfigs = loadConfigs(configPath, shardIndex)
      agentConfigs.mapIndexed { index, config ->
        // population is "/"-prefixed (server format); strip it so it nests under tmpDir, not the filesystem root
        val cacheDir = tmpDir
          .resolve(config.population.trimStart('/'))
          .resolve("agents-$index")
          .resolve("cache")
        createAgentRuntime(config, serverEndpoint, cacheDir, storageOverride, accessToken = accessToken)
      }
    }.toList()

  internal fun loadConfigs(configPath: Path?, shardIndex: Int?): List<HiveAgentConfig> {
    if (configPath != null) {
      val absolutePath = configPath.toAbsolutePath()
      return Files.newInputStream(absolutePath).use { parseAgents(it, absolutePath.parent, shardIndex) }
    }
    val resourceStream = AgentHiveControl::class.java.getResourceAsStream("/simulation.yaml")
      ?: error("simulation.yaml not found in resources")
    return resourceStream.use { parseAgents(it, shardIndex = shardIndex) }
  }

  suspend fun prepareRuntimes(
    serverEndpoint: String,
    agentsDir: Path,
    tmpDir: Path,
    storageOverride: ArtifactStorageSpec? = null,
    accessToken: String? = null,
  ) = withContext(Dispatchers.IO) {
    Files.walk(agentsDir).filter { it.isRegularFile() && it.extension == "yaml" }.toList()
  }.flatMap { configPath ->
    configPath.toFile().inputStream()
      .use { parseAgents(it, configPath.toAbsolutePath().parent ?: cwd()) }
      .mapIndexed { index, config ->
        // population is "/"-prefixed (server format); strip it so it nests under tmpDir, not the filesystem root
        val cacheDir = tmpDir
          .resolve(config.population.trimStart('/'))
          .resolve("${configPath.fileName.nameWithoutExtension}-$index")
          .resolve("cache")
        createAgentRuntime(config, serverEndpoint, cacheDir, storageOverride, accessToken = accessToken)
      }
  }.toList()

  fun runAll(agents: List<AgentApi>) {
    log.info("Agent hive contains ${agents.size} agents")
    agents.forEach { agent ->
      runningJobs.add(scope.launch {
        agent.start()
        cancelWait.await()
        agent.close()
      })
    }
  }

  fun stop() {
    cancelWait.complete(Unit)
  }

  suspend fun wait() {
    runningJobs.joinAll()
    scope.cancel()
  }

  suspend fun createAgentRuntime(
    config: HiveAgentConfig,
    serverEndpoint: String,
    cacheDir: Path,
    storageOverride: ArtifactStorageSpec? = null,
    server: AssignerAgentApi? = null,
    accessToken: String? = null,
    localBridgeDir: Path? = null,
  ): AgentApi {
    val agent = AgentFactory.create(
      AgentConfig(
        serverEndpoint = serverEndpoint,
        serverOverride = server,
        population = config.population,
        version = Version.parse(config.version),
        cacheDir = cacheDir,
        retryDelay = Duration.ofSeconds(1),
        storageOverride = storageOverride,
        memoryLimitMb = System.getenv("IFED_SANDBOX_MEMORY_LIMIT_MB")?.toIntOrNull() ?: availableMemoryMb(),
        cpuLimit = 1,
        pidsLimit = System.getenv("IFED_SANDBOX_PIDS_LIMIT")?.toIntOrNull() ?: 128,
        workerCount = System.getenv("IFED_SANDBOX_WORKER_COUNT")?.toIntOrNull() ?: 1,
        workerIdleTimeout = Duration.ofMinutes(10),
        datasetRetentionFrequency = 100,
        hardwareProbe = OshiHardwareProbe(),
        cpuStats = OshiCpuStatsSource(),
        allowPytorchCuda = System.getenv("IFED_ALLOW_PYTORCH_CUDA")?.lowercase() == "true",
        shareLog = true,
        accessToken = accessToken,
        localBridgeDir = localBridgeDir,
      )
    )

    config.datasets.forEach { spec ->
      agent.dataset(spec.name, spec.schema).use { writer ->
        spec.records.forEach { writer.write(it) }
      }
    }

    return agent
  }
}
