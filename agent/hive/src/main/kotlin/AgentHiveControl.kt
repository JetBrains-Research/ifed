package org.jetbrains.ifed.agent.hive

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import kotlinx.coroutines.*
import net.bytebuddy.ByteBuddy
import net.bytebuddy.description.annotation.AnnotationDescription
import net.bytebuddy.dynamic.loading.ClassLoadingStrategy
import net.bytebuddy.jar.asm.Opcodes
import org.jetbrains.ifed.agent.api.AgentApi
import org.jetbrains.ifed.agent.api.Dataset
import org.jetbrains.ifed.agent.api.TypedDatasetWriter
import org.jetbrains.ifed.agent.factory.AgentConfig
import org.jetbrains.ifed.agent.factory.AgentFactory
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.assigner.api.http.AssignerApi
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
import kotlin.reflect.KClass

data class DatasetYamlSpec(
  val name: String,
  val schema: Map<String, String>?,
  val data: List<Map<String, Any>>?,
  val dataRef: String?,
)

data class AgentYamlSpec(
  val datasets: List<DatasetYamlSpec>?,
  val version: String?,
  val population: String?,
)

fun parseAgents(yamlStream: InputStream): List<HiveAgentConfig> {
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
    val datasets = spec.datasets?.map { dataset ->
      val hasData = dataset.data != null
      val hasDataRef = dataset.dataRef != null

      if (hasData && hasDataRef) {
        error("Dataset '${dataset.name}': both 'data' and 'dataRef' are specified, only one is allowed")
      }
      if (!hasData && !hasDataRef) {
        error("Dataset '${dataset.name}': either 'data' or 'dataRef' must be specified")
      }

      HiveDatasetConfig(
        name = dataset.name,
        schema = dataset.schema ?: error("Dataset '${dataset.name}': schema required"),
        records = dataset.data?.asSequence() ?: emptySequence(),
      )
    } ?: emptyList()

    HiveAgentConfig(version, population, datasets)
  }
}

fun parseAgents(yamlFile: File): List<HiveAgentConfig> {
  return yamlFile.inputStream().use { stream ->
    parseAgents(stream)
  }
}

private val typeMap = mapOf(
  "Int" to Int::class.java,
  "Long" to Long::class.java,
  "Double" to Double::class.java,
  "Float" to Float::class.java,
  "Boolean" to Boolean::class.java,
  "String" to String::class.java,
)

fun buildDatasetClass(name: String, schema: Map<String, String>): KClass<*> {
  var builder = ByteBuddy()
    .subclass(Any::class.java)
    .name("org.jetbrains.ifed.agent.hive.dynamic.${name.replaceFirstChar { it.uppercase() }}Record")
    .annotateType(
      AnnotationDescription.Builder.ofType(Dataset::class.java)
        .define("name", name)
        .build()
    )

  for ((fieldName, typeName) in schema) {
    val fieldType = typeMap[typeName] ?: error("Unsupported type '$typeName' for field '$fieldName'")
    builder = builder.defineField(fieldName, fieldType, Opcodes.ACC_PUBLIC)
  }

  return builder.make()
    .load(AgentHiveControl::class.java.classLoader, ClassLoadingStrategy.Default.WRAPPER)
    .loaded.kotlin
}

fun createInstance(clazz: KClass<*>, data: Map<String, Any>): Any {
  val instance = clazz.java.getDeclaredConstructor().newInstance()
  for ((fieldName, value) in data) {
    val field = clazz.java.getField(fieldName)
    field.set(instance, coerceType(value, field.type))
  }
  return instance
}

@Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
private fun coerceType(value: Any, targetType: Class<*>): Any = when (targetType) {
  Int::class.java, Integer::class.java -> (value as Number).toInt()
  Long::class.java, java.lang.Long::class.java -> (value as Number).toLong()
  Double::class.java, java.lang.Double::class.java -> (value as Number).toDouble()
  Float::class.java, java.lang.Float::class.java -> (value as Number).toFloat()
  Boolean::class.java, java.lang.Boolean::class.java -> value as Boolean
  String::class.java -> value.toString()
  else -> value
}

class AgentHiveControl {
  companion object {
    val log: Logger = LoggerFactory.getLogger(AgentHiveControl::class.java)
  }

  val cancelWait = CompletableDeferred<Unit>()
  val runningJobs = mutableListOf<Job>()
  val scope = CoroutineScope(Dispatchers.Default)

  suspend fun prepareRuntimes(serverEndpoint: String, tmpDir: Path, storageOverride: ArtifactStorageSpec? = null) =
    withContext(Dispatchers.IO) {
      val resourceStream = AgentHiveControl::class.java.getResourceAsStream("/agents.yaml")
        ?: error("agents.yaml not found in resources")

      val agentConfigs = resourceStream.use { parseAgents(it) }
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
    Files.walk(agentsDir).filter { it.isRegularFile() && it.extension == "yaml" }.toList()
  }.flatMap { configPath ->
    configPath.toFile().inputStream()
      .use { parseAgents(it) }
      .mapIndexed { index, config ->
        val cacheDir = tmpDir
          .resolve(config.population)
          .resolve("${configPath.fileName.nameWithoutExtension}-$index")
          .resolve("cache")
        createAgentRuntime(config, serverEndpoint, cacheDir, storageOverride)
      }
  }.toList()

  fun runAll(agents: List<AgentApi>) {
    log.info("Agent hive contains ${agents.size} agents")
    agents.forEach { agent ->
      runningJobs.add(scope.launch {
        agent.start()
        while (cancelWait.isActive) {
          delay(1000)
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
    config: HiveAgentConfig,
    serverEndpoint: String,
    cacheDir: Path,
    storageOverride: ArtifactStorageSpec? = null,
    server: AssignerApi? = null,
  ): AgentApi {
    val agent = AgentFactory.create(
      AgentConfig(
        serverEndpoint = serverEndpoint,
        server = server,
        population = config.population,
        version = Version.parse(config.version),
        cacheDir = cacheDir,
        retryDelay = Duration.ofSeconds(1),
        storageOverride = storageOverride,
        memoryLimitMb = 512,
        cpuLimit = 1,
        workerCount = 1,
        workerIdleTimeout = Duration.ofMinutes(10),
        datasetRetentionFrequency = 100,
      )
    )

    config.datasets.forEach { spec ->
      val clazz = buildDatasetClass(spec.name, spec.schema)

      @Suppress("UNCHECKED_CAST")
      val writer = agent.dataset(clazz) as TypedDatasetWriter<Any>
      spec.records.forEach { map ->
        writer.write(createInstance(clazz, map))
      }
    }

    return agent
  }
}
