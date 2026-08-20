package org.jetbrains.ifed.agent.factory

import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.ifed.agent.api.AgentApi
import org.jetbrains.ifed.agent.api.CpuStatsSource
import org.jetbrains.ifed.agent.api.HardwareProbe
import org.jetbrains.ifed.agent.core.*
import org.jetbrains.ifed.common.std.deleteRecursivelyNoFollow
import org.jetbrains.ifed.common.std.resourceOrNull
import org.jetbrains.ifed.common.types.EngineCapabilities
import org.jetbrains.ifed.common.types.HardwareCapabilities
import org.jetbrains.ifed.dataset.api.DatasetStorage
import org.jetbrains.ifed.dataset.api.RetentionPolicy
import org.jetbrains.ifed.dataset.common.TypedDatasetWriterImpl
import org.jetbrains.ifed.engine.api.agent.DiagnosticRecord
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.assigner.api.http.AssignerAgentApi
import org.jetbrains.ifed.assigner.client.AssignerClient
import org.jetbrains.ifed.assigner.client.AssignerUnavailableException
import org.jetbrains.ifed.assigner.client.AuthAgentClient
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
import java.util.concurrent.atomic.AtomicReference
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
  // Native-backed probes are the embedder's to supply, so this build pins neither the library nor the JNA it
  // binds to. hive passes the oshi-backed pair it owns; a host that already ships oshi (an IDE) passes
  // implementations compiled against its own copy; the CLI passes neither. Both default to absent, and
  // absent degrades rather than fails: no cpuStats means the scheduler stops yielding to user load, no
  // hardwareProbe means GPU name and VRAM are unreported (presence still comes from sandbox diagnostics).
  val cpuStats: CpuStatsSource? = null,
  val hardwareProbe: HardwareProbe? = null,
  val datasetRetention: RetentionPolicy = RetentionPolicy(),
  val datastoreDir: Path = cacheDir.resolve("datastore"),
  val allowPytorchCuda: Boolean = false,
  val shareLog: Boolean = false,
  val shareLogLevel: String = "INFO",
  val shareLogToken: String? = null,
  // Two distinct, mutually-exclusive credential modes (accessTokenProvider wins if both are set):
  //
  // accessToken — an already-usable bearer sent to the assigner AS-IS (GCP API key or a pre-minted
  // token). Used by the CLI (--access-token / IFED_ACCESS_TOKEN) and hive agents. It is NOT a JBA token
  // and must not go through the session exchange, which is why it can't be folded into the provider.
  val accessToken: String? = null,
  // accessTokenProvider — supplies a short-lived JBA token (id or OAuth access token). The client
  // exchanges it once for an ifed session token (via /auth/v1/session:create) and keeps that refreshed,
  // so a long-running agent never presents an expired credential. Embedders (e.g. the IDE plugin) pass a
  // lambda that fetches the current token; it is re-invoked only to bootstrap or re-establish the session.
  val accessTokenProvider: (suspend () -> String?)? = null,

  // Classloader for loading bundled resources (e.g. bridge-version.txt).
  // In environments with isolated classloaders (e.g. IntelliJ plugins), the default
  // classloader may not see resources in the agent jar. Pass the classloader that
  // loaded the calling code to ensure resources are found.
  val resourceClassLoader: ClassLoader = AgentConfig::class.java.classLoader,

  // for testing and tool purposes
  val storageOverride: ArtifactStorageSpec? = null,
  val serverOverride: AssignerAgentApi? = null,
  // Local dev: use an already-built bridge dir (engine/pytorch/agent/build/native-libs) instead of downloading.
  val localBridgeDir: Path? = null,
)

object AgentFactory {
  private val log = LoggerFactory.getLogger(AgentFactory::class.java)
  private val DIAGNOSTIC_TIMEOUT = 120.seconds

  suspend fun create(config: AgentConfig): AgentApi {
    // Nothing else can reach the datastore or the worker pool if we fail before returning an AgentApi.
    val opened = mutableListOf<AutoCloseable>()
    try {
      return build(config, opened)
    } catch (e: Throwable) {
      opened.asReversed().forEach { resource ->
        try {
          resource.close()
        } catch (ce: Exception) {
          log.warn("Failed to release {} after agent creation failed: {}", resource::class.simpleName, ce.message)
        }
      }
      throw e
    }
  }

  private suspend fun build(config: AgentConfig, opened: MutableList<AutoCloseable>): AgentApi {
    // Stage 1: System capabilities (needed for dependency resolution)
    val system = CapabilityCollector.collectSystem()
    log.info("System capabilities: {}", system)

    // Stage 2: Hardware capabilities (from config limits + the embedder's hardware probe)
    config.hardwareProbe?.let { log.info("Hardware probe: {}", it.describe()) }
    config.cpuStats?.let { log.info("CPU stats source: {}", it.describe()) }
    val hardware = CapabilityCollector.collectHardware(
      config.memoryLimitMb, config.cpuLimit, config.datastoreDir, config.hardwareProbe,
    )
    log.info("Hardware capabilities: {}", hardware)

    // Single per-request credential source. accessTokenProvider (a short-lived JBA token) is exchanged
    // for a refreshable session when the auth API is wired; accessToken (CLI/hive GCP keys) is sent as-is
    // by leaving auth unset. accessTokenProvider wins when both are configured.
    val jbaTokenProvider = config.accessTokenProvider
    val assigner = config.serverOverride ?: AssignerClient(
      endpoint = config.serverEndpoint,
      logApiKey = config.shareLogToken,
      auth = if (jbaTokenProvider != null) AuthAgentClient(config.serverEndpoint) else null,
      tokenProvider = jbaTokenProvider ?: config.accessToken?.let { token -> suspend { token } },
    )
    val datastoreDir = config.datastoreDir
    val datasets = ChronicleQueueDatasetStorage(
      ChronicleQueueDatasetStorageContext(
        datastoreDir = datastoreDir,
        retentionFrequency = config.datasetRetentionFrequency,
      )
    ).also { opened += it }

    // Resolve dependencies using system capabilities
    val resolver = DependencyResolver(config.cacheDir, assigner, system, allowGpu = config.allowPytorchCuda, resourceClassLoader = config.resourceClassLoader, localBridgeDir = config.localBridgeDir)

    val pidCollector = WorkloadPidCollector()
    // Persistent (survives worker recycling) + sandbox-writable dir for durable worker logs.
    val workerLogDir = datastoreDir.parent.resolve("worker-logs").also { Files.createDirectories(it) }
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
          readablePaths = listOfNotNull(datastoreDir, resolver.dependencyDir, resolver.libraryDir, config.localBridgeDir),
          writablePaths = listOf(workerLogDir),
        ),
        gpuEnabled = config.allowPytorchCuda,
        workerLogDir = workerLogDir,
      ),
      pidObserver = pidCollector
    ).also { opened += it }

    // Stage 3: dependencies and engine capabilities (from sandbox diagnostics). The dependency manifest
    // comes from the assigner, so this is the only stage an outage can block. Everything above is local,
    // which is why the block is a retriable unit instead of straight-line code: datasets are already
    // writable, and failing create() here would stop collection over a server the collectors never need.
    val gpuDevice = AtomicReference<String?>()
    val bootstrap: suspend () -> Capabilities = {
      resolver.resolveAll()
      val diagVersion = writeDiagnosticDataset(datastoreDir, datasets)
      engines.start()
      val (engine, updatedHardware) = runDiagnostics(engines, hardware, "Diag", diagVersion)

      // Only meaningful when pytorch actually came up in diagnostics.
      val pytorchAbi =
        if (engine.pytorch == true) resourceOrNull(config.resourceClassLoader, "agent-abi-version.txt") else null
      val engineWithBridge = engine.copy(pytorchAbi = pytorchAbi)
      log.info("Engine capabilities: {}", engineWithBridge)

      gpuDevice.set(updatedHardware.gpuDevice)
      Capabilities(system, updatedHardware, engineWithBridge).also { log.info("Final capabilities: {}", it) }
    }

    // A retried outage arrives typed and without a useful stack, so it is reported as a plain warning.
    // Anything else (an unreadable cache dir, a sandbox that cannot spawn) is a real defect and still fails.
    val capabilities = try {
      bootstrap()
    } catch (e: AssignerUnavailableException) {
      log.warn(
        "The assigner is unreachable, so no dependency or engine is resolved yet: {}. Datasets keep " +
        "collecting locally; the runtime retries the bootstrap with backoff before its first round.", e.message
      )
      null
    }

    val executor = TaskExecutor(config.cacheDir.resolve("executor"), engines, config.storageOverride) { gpuDevice.get() }
    val historyRetention = RetentionPolicy(
      maxSizeBytes = config.historyMaxSizeBytes,
      maxAge = config.historyMaxAgeDays.days,
    )
    val history = TaskHistoryStorage(datasets, historyRetention).also { opened += it }
    // A supervisor with no CPU stats source, or one whose source cannot read the counters, degrades to no-op:
    // the agent keeps working, it just stops yielding to user load. See CpuAwareSystemLoadDetector.createOrNull.
    val supervisorConfig = config.supervisor
    val cpuStats = config.cpuStats
    val supervisor = when {
      supervisorConfig == null -> SystemLoadDetectorNoOp()
      cpuStats == null -> {
        log.warn("A supervisor is configured but no cpuStats source was supplied, load-aware scheduling is off")
        SystemLoadDetectorNoOp()
      }
      else -> CpuAwareSystemLoadDetector.createOrNull(supervisorConfig, pidCollector, cpuStats)
              ?: SystemLoadDetectorNoOp()
    }

    val ctx = AgentRuntimeContext(
      population = config.population,
      version = config.version,
      retryDelay = config.retryDelay,
      storageOverride = config.storageOverride,
      datasetRetention = config.datasetRetention,
      capabilities = capabilities ?: Capabilities(system, hardware, EngineCapabilities()),
      workerCount = config.workerCount,
    )

    if (config.shareLog) {
      installRemoteLogAppender(assigner, config.shareLogLevel)
    }

    return AgentRuntime(
      ctx, assigner, executor, history, datasets, supervisor,
      bootstrap = if (capabilities == null) bootstrap else null,
    )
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

  private fun installRemoteLogAppender(assigner: AssignerAgentApi, level: String) {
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
      deleteRecursivelyNoFollow(diagDir)
    }
    writer.use { it.write(DiagnosticRecord(x = 1, y = 2.0f)) }
    return writer.version
  }

}
