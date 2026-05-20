package org.jetbrains.ifed.tool

import io.ktor.server.engine.*
import io.ktor.server.routing.*
import io.temporal.client.WorkflowClient
import io.temporal.worker.Worker
import io.temporal.worker.WorkerFactory
import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.agent.api.AgentApi
import org.jetbrains.ifed.agent.hive.AgentHiveControl
import org.jetbrains.ifed.agent.hive.HiveAgentConfig
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.assigner.core.AssignerCore
import org.jetbrains.ifed.assigner.core.AssignerCoreContext
import org.jetbrains.ifed.assigner.core.DependencyConfig
import org.jetbrains.ifed.assigner.core.DependencyRegistryOverStorage
import org.jetbrains.ifed.assigner.service.assignerRoutes
import org.jetbrains.ifed.common.server.createServer
import org.jetbrains.ifed.driver.api.http.DriverApi
import org.jetbrains.ifed.driver.api.http.FederatedTask
import org.jetbrains.ifed.driver.api.http.FederatedTaskStatus
import org.jetbrains.ifed.driver.api.temporal.Constants.Companion.DRIVER_TASK_QUEUE
import org.jetbrains.ifed.driver.core.DriverCore
import org.jetbrains.ifed.driver.core.FederatedIterationWorkflowImpl
import org.jetbrains.ifed.driver.core.FederatedTaskWorkflowImpl
import org.jetbrains.ifed.driver.service.driverRoutes
import org.jetbrains.ifed.engine.api.server.NoopTaskEnvironmentFactory
import org.jetbrains.ifed.engine.factory.sandbox.server.TaskEnvironmentFactoryImpl
import org.jetbrains.ifed.engine.pytorch.server.PipInstallPolicy
import org.jetbrains.ifed.engine.factory.sandbox.server.SandboxServerEngineConfig
import org.jetbrains.ifed.engine.factory.sandbox.server.SandboxServerEngineFactory
import org.jetbrains.ifed.engine.pytorch.common.PytorchPaths
import org.jetbrains.ifed.engine.pytorch.server.PytorchPythonRuntime
import org.jetbrains.ifed.engine.pytorch.server.PytorchServerRuntimeProbe
import org.jetbrains.ifed.engine.pytorch.server.PytorchTaskEnvironment
import org.jetbrains.ifed.engine.sandbox.isolation.api.IsolationConfig
import org.jetbrains.ifed.engine.sandbox.pool.WorkerPoolConfig
import org.jetbrains.ifed.executor.api.Catalog
import org.jetbrains.ifed.executor.api.Constants.Companion.EXECUTION_TASK_QUEUE
import org.jetbrains.ifed.executor.core.ExecutionActivityImpl
import org.jetbrains.ifed.executor.service.executorCatalogRoutes
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories

class Simulator(
  private val workDir: Path,
  private val agentConfigs: List<HiveAgentConfig> = emptyList(),
  private val depsStorage: ArtifactStorageSpec? = null,
) : DriverApi, AutoCloseable {
  companion object {
    private val log = LoggerFactory.getLogger(Simulator::class.java)
    val DEFAULT_POOL_CONFIG = WorkerPoolConfig(workerCount = 1, idleTimeout = Duration.ofMinutes(1))

    private data class ServerSandboxSetup(
      val isolation: IsolationConfig,
      val extraEnv: Map<String, String>,
    )

    private fun serverSandboxSetup(): ServerSandboxSetup {
      val readablePaths = mutableListOf<Path>()
      val venvDir = PytorchPaths.VENV_DIR ?: return ServerSandboxSetup(
        isolation = IsolationConfig(memoryLimitMb = 512, cpuLimit = 1),
        extraEnv = emptyMap(),
      )
      readablePaths.add(venvDir)
      val extraEnv = mutableMapOf<String, String>()
      try {
        val runtime: PytorchPythonRuntime = PytorchServerRuntimeProbe.probe(venvDir)
        readablePaths.add(runtime.basePrefix)
        readablePaths.addAll(runtime.extraReadablePaths)
        extraEnv["IFED_LIBPYTHON_PATH"] = runtime.libpython.toAbsolutePath().toString()
      } catch (e: Exception) {
        log.warn("Failed to probe venv Python runtime; libpython will be resolved by fallback glob: ${e.message}")
      }
      return ServerSandboxSetup(
        isolation = IsolationConfig(memoryLimitMb = 512, cpuLimit = 1, readablePaths = readablePaths),
        extraEnv = extraEnv,
      )
    }

    val DEFAULT_ASSIGNER_CONTEXT = AssignerCoreContext(
      longPollTimeout = Duration.ofSeconds(10),
      pollerInterval = Duration.ofMillis(500),
      contributionSizeLimitMb = 100,
      accessTtl = Duration.ofMinutes(15),
    )
    private val DEPS_BASE_URL = System.getenv("IFED_DEPS_BASE_URL")
      ?: "https://packages.jetbrains.team/files/p/fed/fedor/ifed"
  }

  private val execDir = workDir.resolve("exec")
  private val serverSandbox = serverSandboxSetup()
  private val catalog = mapOf("pytorch" to PytorchTaskEnvironment.catalog)
  private val engineFactory = SandboxServerEngineFactory(
    SandboxServerEngineConfig(
      pool = DEFAULT_POOL_CONFIG,
      venvDir = PytorchPaths.VENV_DIR?.toString(),
      isolation = serverSandbox.isolation,
      extraEnv = serverSandbox.extraEnv,
      envFactory = PytorchPaths.VENV_DIR?.let {
        TaskEnvironmentFactoryImpl(it, PipInstallPolicy(
          indexUrl = "https://pypi.org/simple/",
          extraAllowedHosts = emptyList(),
          timeoutSecs = 120,
        ))
      } ?: NoopTaskEnvironmentFactory,
    )
  )

  private val embeddedTemporal: EmbeddedTemporalServer = EmbeddedTemporalServer()
  private val workflowClient: WorkflowClient = embeddedTemporal.workflowClient
  private val workerFactory: WorkerFactory = WorkerFactory.newInstance(workflowClient)
  private val driverWorker: Worker = workerFactory.newWorker(DRIVER_TASK_QUEUE)
  private val executorWorker: Worker = workerFactory.newWorker(EXECUTION_TASK_QUEUE)

  private val agents: MutableList<AgentApi> = mutableListOf()
  private val storageSpec = ArtifactStorageSpec.Fs(workDir)
  private val driver = DriverCore(workflowClient, storageSpec)
  private val dependencyRegistry = DependencyRegistryOverStorage(
    DependencyConfig(
      storageSpec = depsStorage ?: ArtifactStorageSpec.Http(DEPS_BASE_URL),
    )
  )
  private val assigner = AssignerCore(DEFAULT_ASSIGNER_CONTEXT, workflowClient, dependencyRegistry)
  private val hive = AgentHiveControl()

  private var httpServer: EmbeddedServer<*, *>? = null
  var resolvedPort: Int = 0
    private set

  fun start() = runBlocking {
    engineFactory.start()
    driverWorker.registerWorkflowImplementationTypes(
      FederatedTaskWorkflowImpl::class.java,
      FederatedIterationWorkflowImpl::class.java
    )

    executorWorker.registerActivitiesImplementations(ExecutionActivityImpl(engineFactory, execDir))
    workerFactory.start()
    assigner.start()
    log.info("Start agents: ${agentConfigs.size}")
    agentConfigs.forEachIndexed { index, config -> agents.add(createAgent(config, index)) }
    agents.forEach { it.start() }
  }

  fun startHttpServer(port: Int, host: String = "127.0.0.1") = runBlocking {
    httpServer = createServer(port, host) {
      routing {
        driverRoutes(driver)
        assignerRoutes(assigner)
        executorCatalogRoutes(catalog)
      }
    }
    httpServer!!.start(wait = false)
    resolvedPort = httpServer!!.engine.resolvedConnectors().first().port
    log.info("HTTP server started on $host:$resolvedPort")
  }

  override suspend fun createTask(task: FederatedTask): FederatedTaskStatus = driver.createTask(task)
  override suspend fun getTaskStatus(taskId: String): FederatedTaskStatus = driver.getTaskStatus(taskId)
  override suspend fun getUploads(targets: List<String>) = driver.getUploads(targets)

  private suspend fun createAgent(config: HiveAgentConfig, index: Int): AgentApi {
    val cacheDir = workDir.resolve("agents-$index").createDirectories()
    return hive.createAgentRuntime(config, "", cacheDir, null, assigner)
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
    engineFactory.close()
  }
}
