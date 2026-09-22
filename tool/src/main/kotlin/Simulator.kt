package org.jetbrains.ifed.tool

import io.ktor.server.engine.*
import io.ktor.server.routing.*
import io.temporal.client.WorkflowClient
import io.temporal.worker.Worker
import io.temporal.worker.WorkerFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.agent.api.AgentApi
import org.jetbrains.ifed.agent.hive.AgentHiveControl
import org.jetbrains.ifed.common.pyruntime.PythonRuntimeProbe
import org.jetbrains.ifed.common.std.deleteRecursivelyNoFollow
import org.jetbrains.ifed.agent.hive.HiveAgentConfig
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.assigner.core.AssignerCore
import org.jetbrains.ifed.assigner.core.AssignerCoreContext
import org.jetbrains.ifed.assigner.core.DependencyConfig
import org.jetbrains.ifed.assigner.core.DependencyRegistryOverStorage
import org.jetbrains.ifed.assigner.service.assignerRoutes
import org.jetbrains.ifed.common.server.createServer
import org.jetbrains.ifed.driver.api.http.DriverApi
import org.jetbrains.ifed.driver.api.http.FederatedIterationSpec
import org.jetbrains.ifed.driver.api.http.FederatedTask
import org.jetbrains.ifed.driver.api.http.FederatedTaskStatus
import org.jetbrains.ifed.driver.api.temporal.Constants.Companion.DRIVER_TASK_QUEUE
import org.jetbrains.ifed.driver.core.DriverCore
import org.jetbrains.ifed.driver.core.FederatedIterationWorkflowImpl
import org.jetbrains.ifed.driver.core.FederatedTaskWorkflowImpl
import org.jetbrains.ifed.driver.service.driverRoutes
import org.jetbrains.ifed.engine.factory.sandbox.server.SandboxServerEngineConfig
import org.jetbrains.ifed.engine.factory.sandbox.server.SandboxServerEngineFactory
import org.jetbrains.ifed.engine.factory.sandbox.server.TaskEnvironmentFactoryImpl
import org.jetbrains.ifed.engine.pytorch.server.PytorchTaskEnvironment
import org.jetbrains.ifed.engine.sandbox.isolation.api.IsolationConfig
import org.jetbrains.ifed.engine.sandbox.pool.WorkerPoolConfig
import org.jetbrains.ifed.executor.api.Constants.Companion.EXECUTION_TASK_QUEUE
import org.jetbrains.ifed.executor.api.Catalog
import org.jetbrains.ifed.driver.service.ExecutorRuntimeSource
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.engine.pytorch.common.PytorchRuntime
import org.jetbrains.ifed.executor.api.ExecutorApi
import org.jetbrains.ifed.meter.api.temporal.Constants.Companion.METER_TASK_QUEUE
import org.jetbrains.ifed.meter.core.MetricsActivityImpl
import org.jetbrains.ifed.meter.core.StdoutMetricsBackend
import org.jetbrains.ifed.executor.core.ExecutionActivityImpl
import org.jetbrains.ifed.executor.core.ExecutorCore
import org.jetbrains.ifed.executor.service.executorCatalogRoutes
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

class Simulator(
  private val workDir: Path,
  private val agentConfigs: List<HiveAgentConfig> = emptyList(),
) : DriverApi, ExecutorApi, AutoCloseable {
  companion object {
    private val log = LoggerFactory.getLogger(Simulator::class.java)
    val DEFAULT_POOL_CONFIG = WorkerPoolConfig(workerCount = 1, idleTimeout = Duration.ofMinutes(1))
    private val IFED_PYTORCH_HOME = System.getProperty("ifed.pytorch.home")?.let { Path.of(it) }
      ?: Path.of(System.getProperty("user.home"), ".ifed", "pytorch")

    private val SIMULATION_ROOT = IFED_PYTORCH_HOME.resolve("env").resolve("sim")
    private val EXECUTOR_BASE_DIR = SIMULATION_ROOT.resolve("executor")
    private val EXECUTOR_VENV_DIR = EXECUTOR_BASE_DIR.resolve("venv")

    val DEFAULT_ASSIGNER_CONTEXT = AssignerCoreContext(
      longPollTimeout = Duration.ofSeconds(10),
      pollerInterval = Duration.ofMillis(500),
      contributionSizeLimitMb = 100,
      accessTtl = Duration.ofMinutes(15),
    )
  }

  private val execDir = workDir.resolve("exec")
  private val taskEnvFactory = TaskEnvironmentFactoryImpl(EXECUTOR_VENV_DIR)

  private val executor = ExecutorCore(taskEnvFactory)
  private lateinit var engineFactory: SandboxServerEngineFactory

  private val embeddedTemporal: EmbeddedTemporalServer = EmbeddedTemporalServer()
  private val workflowClient: WorkflowClient = embeddedTemporal.workflowClient
  private val workerFactory: WorkerFactory = WorkerFactory.newInstance(workflowClient)
  private val driverWorker: Worker = workerFactory.newWorker(DRIVER_TASK_QUEUE)
  private val executorWorker: Worker = workerFactory.newWorker(EXECUTION_TASK_QUEUE)
  // stdout metrics backend for local runs; without it a push would stall on METER_TASK_QUEUE until timeout
  private val meterWorker: Worker = workerFactory.newWorker(METER_TASK_QUEUE)

  private val agents: MutableList<AgentApi> = mutableListOf()
  private val storageSpec = ArtifactStorageSpec.Fs(workDir)
  private val driver = DriverCore(workflowClient, storageSpec)
  private val dependencyStorage = System.getenv("IFED_DEPS_BASE_DIR")?.
    let { ArtifactStorageSpec.Fs(Path.of(it)) }
    ?: ArtifactStorageSpec.Http("https://packages.jetbrains.team/files/p/fed/fedor/ifed")

  // Local dev: point agents at an already-built bridge dir (e.g. engine/pytorch/agent/build/native-libs).
  private val localBridgeDir = envPath("IFED_BRIDGE_PATH")

  private val dependencyRegistry = DependencyRegistryOverStorage(DependencyConfig(dependencyStorage))
  private val assigner = AssignerCore(DEFAULT_ASSIGNER_CONTEXT, workflowClient, dependencyRegistry)
  private val hive = AgentHiveControl()

  private var httpServer: EmbeddedServer<*, *>? = null
  var resolvedPort: Int = 0
    private set

  fun start() = runBlocking {
    ensurePytorchVenv()
    val pytorchRuntime = PythonRuntimeProbe.probe(EXECUTOR_VENV_DIR)
    engineFactory = SandboxServerEngineFactory(
      SandboxServerEngineConfig(
        pool = DEFAULT_POOL_CONFIG,
        venvDir = EXECUTOR_VENV_DIR.toString(),
        isolation = IsolationConfig(
          memoryLimitMb = 512,
          cpuLimit = 1,
          readablePaths = buildList {
            add(pytorchRuntime.basePrefix)
            addAll(pytorchRuntime.extraReadablePaths)
          }),
        extraEnv = buildMap {
          put("IFED_LIBPYTHON_PATH", pytorchRuntime.libpython.toAbsolutePath().toString())
          put("PYTHONHOME", pytorchRuntime.basePrefix.toAbsolutePath().toString())
        },
        envFactory = taskEnvFactory,
      )
    )

    engineFactory.start()
    driverWorker.registerWorkflowImplementationTypes(
      FederatedTaskWorkflowImpl::class.java,
      FederatedIterationWorkflowImpl::class.java
    )

    executorWorker.registerActivitiesImplementations(ExecutionActivityImpl(engineFactory, execDir))
    meterWorker.registerActivitiesImplementations(
      MetricsActivityImpl(mapOf("stdout" to StdoutMetricsBackend()), workDir.resolve("meter"))
    )
    workerFactory.start()
    assigner.start()
    log.info("Start agents: ${agentConfigs.size}")
    agentConfigs.forEachIndexed { index, config -> agents.add(createAgent(config, index)) }
    agents.forEach { it.start() }
  }

  fun startHttpServer(port: Int, host: String = "127.0.0.1") = runBlocking {
    httpServer = createServer(port, host) {
      routing {
        driverRoutes(driver, ExecutorRuntimeSource(this@Simulator))
        assignerRoutes(assigner)
        executorCatalogRoutes(executor)
      }
    }
    httpServer!!.start(wait = false)
    resolvedPort = httpServer!!.engine.resolvedConnectors().first().port
    log.info("HTTP server started on $host:$resolvedPort")
  }

  // The local stack runs the same comparison the remote driver does, so a mismatched task
  // venv fails here rather than inside the first iteration.
  override suspend fun validateTask(task: FederatedTask) {
    require(!task.computation.policy.require.runtimeVersion.isNullOrBlank()) {
      "the task must declare require.runtime-version: which agent runtime versions it accepts"
    }
    val engine = task.computation.engine
    val server = catalog().dependencies[engine.type.name.lowercase()].orEmpty()
    if (server.containsKey(PytorchRuntime.ABI)) {
      require(!task.computation.policy.require.engineVersion.isNullOrEmpty()) {
        "the task must declare require.engine-version: which agent ABI versions can run this plan"
      }
    }
    for ((fact, expected) in server) {
      val declared = engine.runtime[fact]
      val matches =
        if (fact == PytorchRuntime.ABI) declared?.substringBefore('.') == expected.substringBefore('.')
        else declared == expected
      require(matches) { "the task venv reports $fact=$declared, simulation runs $expected" }
    }
  }

  override suspend fun createTask(task: FederatedTask, idempotencyKey: String?): FederatedTaskStatus =
    driver.createTask(task, idempotencyKey)
  override suspend fun getTaskAttachment(taskId: String) = driver.getTaskAttachment(taskId)
  override suspend fun getTaskStatus(taskId: String): FederatedTaskStatus = driver.getTaskStatus(taskId)
  override suspend fun abortTask(taskId: String, force: Boolean): FederatedTaskStatus = driver.abortTask(taskId, force)
  override suspend fun getUploads(targets: List<String>) = driver.getUploads(targets)
  override suspend fun createIteration(taskId: String, spec: FederatedIterationSpec) = driver.createIteration(taskId, spec)
  override suspend fun listIterations(taskId: String, from: Long, limit: Int) = driver.listIterations(taskId, from, limit)
  override suspend fun getIteration(taskId: String, iterationNumber: Long) = driver.getIteration(taskId, iterationNumber)
  override suspend fun cancelIteration(taskId: String, iterationNumber: Long) = driver.cancelIteration(taskId, iterationNumber)

  // Answering this probes the executor venv, and `task run` validates before start(),
  // so the venv has to exist by now — on a fresh machine nothing has built it yet.
  override suspend fun catalog(): Catalog {
    ensurePytorchVenv()
    return executor.catalog()
  }

  private var pytorchVenvPrepared = false
  private val pytorchVenvLock = Mutex()

  private suspend fun ensurePytorchVenv() = pytorchVenvLock.withLock {
    if (!pytorchVenvPrepared) {
      preparePytorchVenv()
      pytorchVenvPrepared = true
    }
  }

  private suspend fun preparePytorchVenv() {
    EXECUTOR_BASE_DIR.createDirectories()
    val projectDir = withContext(Dispatchers.IO) { Files.createTempDirectory("ifed-pytorch-executor-") }
    try {
      val pyproject = PytorchTaskEnvironment::class.java
        .getResourceAsStream("/pyproject.toml")
        ?.bufferedReader()
        ?.use { it.readText() }
        ?: error("pyproject.toml not found in engine:pytorch:server resources")
      projectDir.resolve("pyproject.toml").writeText(pyproject)
      // --inexact: the sync must add the executor runtime, not own the venv. An exact sync prunes
      // everything the pyproject does not name, including the repo-built ifed packages the test
      // layout installs into this venv, which leaves later plan compilations without `ifed`.
      Shell.run(
        listOf("uv", "sync", "--inexact", "--project", projectDir.toString(), "--no-install-project"),
        env = mapOf("UV_PROJECT_ENVIRONMENT" to EXECUTOR_VENV_DIR.toAbsolutePath().toString()),
      )
    } finally {
      deleteRecursivelyNoFollow(projectDir)
    }
  }

  private suspend fun createAgent(config: HiveAgentConfig, index: Int): AgentApi {
    val cacheDir = workDir.resolve("agents-$index").createDirectories()
    return hive.createAgentRuntime(config, "", cacheDir, null, assigner, localBridgeDir = localBridgeDir)
  }

  override fun close() = runBlocking {
    log.info("Stop simulation")
    agents.forEach {
      try {
        it.close()
      } catch (e: Exception) {
        log.warn("Error closing agent: ${e.message}")
      }
    }

    assigner.close()
    driver.close()
    try {
      workerFactory.shutdownNow()
      workerFactory.awaitTermination(5, TimeUnit.SECONDS)
    } catch (e: Exception) {
      log.warn("Error during worker shutdown: ${e.message}")
    }
    httpServer?.stop(1000, 5000)
    embeddedTemporal.close()
    if (::engineFactory.isInitialized) engineFactory.close()
  }
}
