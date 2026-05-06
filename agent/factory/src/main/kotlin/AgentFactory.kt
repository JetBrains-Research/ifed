package org.jetbrains.ifed.agent.factory

import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.ifed.agent.api.AgentApi
import org.jetbrains.ifed.agent.core.*
import org.jetbrains.ifed.common.types.EngineCapabilities
import org.jetbrains.ifed.common.types.HardwareCapabilities
import org.jetbrains.ifed.dataset.api.DatasetStorage
import org.jetbrains.ifed.dataset.api.RetentionPolicy
import org.jetbrains.ifed.dataset.common.TypedDatasetWriterImpl
import org.jetbrains.ifed.engine.api.agent.DiagnosticRecord
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.assigner.api.http.AssignerApi
import org.jetbrains.ifed.assigner.client.AssignerClient
import org.jetbrains.ifed.common.types.Capabilities
import org.jetbrains.ifed.dataset.chronicleQueue.ChronicleQueueDatasetStorage
import org.jetbrains.ifed.dataset.chronicleQueue.ChronicleQueueDatasetStorageContext
import org.jetbrains.ifed.engine.factory.sandbox.agent.SandboxAgentEngineConfig
import org.jetbrains.ifed.engine.factory.sandbox.agent.SandboxAgentEngineFactory
import org.jetbrains.ifed.engine.sandbox.isolation.api.IsolationConfig
import org.jetbrains.ifed.engine.sandbox.pool.WorkerPoolConfig
import org.jetbrains.ifed.population.Version
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds

// todo: remove all optional values from AgentConfig
data class AgentConfig(
  val serverEndpoint: String,
  val population: String,
  val version: Version,
  val cacheDir: Path,
  val retryDelay: Duration = Duration.ofSeconds(1),
  val memoryLimitMb: Int = 512,
  val cpuLimit: Int = 1,
  val pidsLimit: Int = 128,
  val workerCount: Int = 1,
  val workerIdleTimeout: Duration = Duration.ofMinutes(10),
  val datasetRetentionFrequency: Long = 100,
  val historyMaxSizeBytes: Long = 100L * 1024 * 1024,
  val historyMaxAgeDays: Long = 7,
  val supervisor: CpuAwareSystemLoadDetectorConfig? = null,
  val datasetRetention: RetentionPolicy = RetentionPolicy(),
  val datastoreDir: Path = cacheDir.resolve("datastore"),
  val allowPytorchCuda: Boolean = false,
  val shareLog: Boolean = false,
  val shareLogLevel: String = "INFO",
  // Bearer credential sent on every assigner request. Either a JB License Manager
  // JWT (for licensed agents) or an API key (for hive agents). Validated server-side
  // by the auth-agent forward-auth middleware.
  val credential: String? = null,

  // Classloader for loading bundled resources (e.g. bridge-version.txt).
  // In environments with isolated classloaders (e.g. IntelliJ plugins), the default
  // classloader may not see resources in the agent jar. Pass the classloader that
  // loaded the calling code to ensure resources are found.
  val resourceClassLoader: ClassLoader = AgentConfig::class.java.classLoader,

  // for testing and tool purposes
  val storageOverride: ArtifactStorageSpec? = null,
  val serverOverride: AssignerApi? = null,
)

object AgentFactory {
  private val log = LoggerFactory.getLogger(AgentFactory::class.java)
  private val DIAGNOSTIC_TIMEOUT = 120.seconds

  suspend fun create(config: AgentConfig): AgentApi {
    // Stage 1: System capabilities (needed for dependency resolution)
    val system = CapabilityCollector.collectSystem()
    log.info("System capabilities: {}", system)

    // Stage 2: Hardware capabilities (from config limits + oshi)
    val hardware = CapabilityCollector.collectHardware(config.memoryLimitMb, config.cpuLimit, config.datastoreDir)
    log.info("Hardware capabilities: {}", hardware)

    val assigner = config.serverOverride ?: AssignerClient(config.serverEndpoint, config.credential)
    val datastoreDir = config.datastoreDir
    val datasets = ChronicleQueueDatasetStorage(
      ChronicleQueueDatasetStorageContext(
        datastoreDir = datastoreDir,
        retentionFrequency = config.datasetRetentionFrequency,
      )
    )

    // Resolve dependencies using system capabilities
    val resolver = DependencyResolver(config.cacheDir, assigner, system, allowGpu = config.allowPytorchCuda, resourceClassLoader = config.resourceClassLoader)
    resolver.resolveAll()

    // Persistent agent-local cache for `preprocess()` output. Lives outside the
    // worker's ephemeral /tmp/ifed-worker-X dir so it survives across iterations.
    val preprocCacheDir = config.cacheDir.resolve("preproc-cache")
    Files.createDirectories(preprocCacheDir)

    val pidCollector = WorkloadPidCollector()
    val engines = SandboxAgentEngineFactory(
      SandboxAgentEngineConfig(
        datasetDir = datastoreDir.toString(),
        dependencyDir = resolver.dependencyDir,
        libraryDir = resolver.libraryDir,
        pool = WorkerPoolConfig(
          workerCount = config.workerCount,
          idleTimeout = config.workerIdleTimeout,
        ),
        isolation = IsolationConfig(
          memoryLimitMb = config.memoryLimitMb,
          cpuLimit = config.cpuLimit,
          pidsLimit = config.pidsLimit,
          readablePaths = listOf(datastoreDir, resolver.dependencyDir, resolver.libraryDir),
          writablePaths = listOf(preprocCacheDir),
        ),
        gpuEnabled = config.allowPytorchCuda,
        preprocessCacheDir = preprocCacheDir,
      ),
      pidObserver = pidCollector
    )

    // Stage 3: Engine capabilities (from sandbox diagnostics)
    val diagVersion = writeDiagnosticDataset(datastoreDir, datasets)
    engines.start()
    val (engine, updatedHardware) = runDiagnostics(engines, hardware, "Diag", diagVersion)
    log.info("Engine capabilities: {}", engine)

    val capabilities = Capabilities(system, updatedHardware, engine)
    log.info("Final capabilities: {}", capabilities)

    val executor = TaskExecutor(config.cacheDir.resolve("executor"), engines, config.storageOverride, updatedHardware.gpuDevice)
    val historyRetention = RetentionPolicy(
      maxSizeBytes = config.historyMaxSizeBytes,
      maxAge = config.historyMaxAgeDays.days,
    )
    val history = TaskHistoryStorage(datasets, historyRetention)
    val supervisor = config.supervisor?.let { CpuAwareSystemLoadDetector(it, pidCollector) } ?: SystemLoadDetectorNoOp()

    val ctx = AgentRuntimeContext(
      population = config.population,
      version = config.version,
      retryDelay = config.retryDelay,
      storageOverride = config.storageOverride,
      datasetRetention = config.datasetRetention,
      capabilities = capabilities,
      workerCount = config.workerCount,
    )

    if (config.shareLog) {
      installRemoteLogAppender(assigner, config.shareLogLevel)
    }

    return AgentRuntime(ctx, assigner, executor, history, datasets, supervisor)
  }

  private suspend fun runDiagnostics(
    engines: SandboxAgentEngineFactory,
    hardware: HardwareCapabilities,
    datasetName: String,
    datasetVersion: String,
  ): Pair<EngineCapabilities, HardwareCapabilities> {
    val response = try {
      withTimeoutOrNull(DIAGNOSTIC_TIMEOUT) {
        engines.diagnoseAll(datasetName, datasetVersion)
      }
    } catch (e: kotlinx.coroutines.CancellationException) {
      throw e
    } catch (e: Exception) {
      log.warn("Engine diagnostics failed: {}", e.message)
      null
    }

    if (response == null) {
      log.warn("Engine diagnostics timed out")
      return EngineCapabilities() to hardware
    }

    log.info("Sandbox diagnostics: engines={}, sandboxHeapMb={}, gpu={}, gpuName={}", response.engines, response.sandboxHeapMb, response.gpuAvailable, response.gpuName)

    var updatedHardware = hardware
    response.sandboxHeapMb?.let { updatedHardware = updatedHardware.copy(sandboxHeapMb = it) }
    // Override oshi-based GPU detection with real GPU availability from sandbox diagnostics
    response.gpuAvailable?.let { gpuAvail ->
      updatedHardware = updatedHardware.copy(
        gpu = gpuAvail,
        gpuName = if (gpuAvail) response.gpuName ?: updatedHardware.gpuName else null,
        gpuDevice = if (gpuAvail) response.gpuDevice else null,
      )
    }

    var kotlinAvailable = false
    var pytorchAvailable = false
    for (engine in response.engines) {
      if (engine.available) {
        log.info("Engine {} is available", engine.engineType)
      } else {
        log.warn("Engine {} is not available: {}", engine.engineType, engine.error)
      }
      when (engine.engineType) {
        "KOTLIN" -> kotlinAvailable = engine.available
        "PYTORCH" -> pytorchAvailable = engine.available
      }
    }

    return EngineCapabilities(kotlin = kotlinAvailable, pytorch = pytorchAvailable) to updatedHardware
  }

  private fun installRemoteLogAppender(assigner: AssignerApi, level: String) {
    val rootLogger = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as ch.qos.logback.classic.Logger
    val logbackLevel = ch.qos.logback.classic.Level.toLevel(level, ch.qos.logback.classic.Level.INFO)

    // Lower org.jetbrains.ifed logger to match forwarding level, cap its console appenders
    val context = rootLogger.loggerContext
    val ifedLogger = context.getLogger("org.jetbrains.ifed")
    val currentLevel = ifedLogger.level ?: ifedLogger.effectiveLevel
    if (!logbackLevel.isGreaterOrEqual(currentLevel)) {
      ifedLogger.iteratorForAppenders().forEach { existingAppender ->
        val consoleFilter = ch.qos.logback.classic.filter.ThresholdFilter()
        consoleFilter.setLevel(currentLevel.toString())
        consoleFilter.context = context
        consoleFilter.start()
        existingAppender.addFilter(consoleFilter)
      }
      ifedLogger.level = logbackLevel
    }

    val appender = RemoteLogAppender(assigner)
    appender.context = rootLogger.loggerContext
    val filter = ch.qos.logback.classic.filter.ThresholdFilter()
    filter.setLevel(logbackLevel.toString())
    filter.start()
    appender.addFilter(filter)

    appender.start()
    rootLogger.addAppender(appender)
    log.info("Remote log appender installed at level {}", logbackLevel)
  }

  private suspend fun writeDiagnosticDataset(datastoreDir: Path, datasets: DatasetStorage): String {
    val writer = TypedDatasetWriterImpl(DiagnosticRecord::class, datasets, RetentionPolicy())
    // Delete stale diagnostic data from previous runs to ensure exactly 1 record.
    // The Kotlin diagnostic expects diag.count()==1; leftover ChronicleQueue records cause mismatches.
    val diagDir = datastoreDir.resolve("Diag").resolve(writer.version)
    if (diagDir.toFile().exists()) {
      diagDir.toFile().deleteRecursively()
    }
    writer.use { it.write(DiagnosticRecord(x = 1, y = 2.0f)) }
    return writer.version
  }

}
