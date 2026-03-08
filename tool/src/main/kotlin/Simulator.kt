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
import org.jetbrains.ifed.assigner.api.temporal.Constants.Companion.ASSIGNMENT_TASK_QUEUE
import org.jetbrains.ifed.assigner.core.AgentSessionWorkflowImpl
import org.jetbrains.ifed.assigner.core.AssignerCore
import org.jetbrains.ifed.assigner.core.AssignerCoreContext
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
import org.jetbrains.ifed.engine.factory.sandbox.server.SandboxServerEngineConfig
import org.jetbrains.ifed.engine.factory.sandbox.server.SandboxServerEngineFactory
import org.jetbrains.ifed.engine.sandbox.isolation.api.IsolationConfig
import org.jetbrains.ifed.engine.sandbox.pool.WorkerPoolConfig
import org.jetbrains.ifed.executor.api.Constants.Companion.EXECUTION_TASK_QUEUE
import org.jetbrains.ifed.executor.core.ExecutionActivityImpl
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories

class Simulator(
  private val workDir: Path,
  private val agentConfigs: List<HiveAgentConfig> = emptyList()
) : DriverApi, AutoCloseable {
  companion object {
    private val log = LoggerFactory.getLogger(Simulator::class.java)
    val DEFAULT_POOL_CONFIG = WorkerPoolConfig(workerCount = 1, idleTimeout = Duration.ofMinutes(1))
    val DEFAULT_ISOLATION_CONFIG = IsolationConfig(memoryLimitMb = 512, cpuLimit = 1)
    val DEFAULT_ASSIGNER_CONTEXT = AssignerCoreContext(
      agentPollInterval = Duration.ofSeconds(5),
      contributionSizeLimitMb = 100,
      accessTtl = Duration.ofMinutes(15),
    )
  }

  private val execDir = workDir.resolve("exec")
  private val engineFactory = SandboxServerEngineFactory(
    SandboxServerEngineConfig(
      pool = DEFAULT_POOL_CONFIG,
      isolation = DEFAULT_ISOLATION_CONFIG,
    )
  )

  private val embeddedTemporal: EmbeddedTemporalServer = EmbeddedTemporalServer()
  private val workflowClient: WorkflowClient = embeddedTemporal.workflowClient
  private val workerFactory: WorkerFactory = WorkerFactory.newInstance(workflowClient)
  private val driverWorker: Worker = workerFactory.newWorker(DRIVER_TASK_QUEUE)
  private val assignerWorker: Worker = workerFactory.newWorker(ASSIGNMENT_TASK_QUEUE)
  private val executorWorker: Worker = workerFactory.newWorker(EXECUTION_TASK_QUEUE)

  private val agents: MutableList<AgentApi> = mutableListOf()
  private val storageSpec = ArtifactStorageSpec.Fs(workDir)
  private val driver = DriverCore(workflowClient, storageSpec)
  private val assigner: AssignerCore = AssignerCore(DEFAULT_ASSIGNER_CONTEXT, workflowClient)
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

    assignerWorker.registerWorkflowImplementationTypes(AgentSessionWorkflowImpl::class.java)
    executorWorker.registerActivitiesImplementations(ExecutionActivityImpl(engineFactory, execDir))
    workerFactory.start()
    log.info("Start agents: ${agentConfigs.size}")
    agentConfigs.forEachIndexed { index, config -> agents.add(createAgent(config, index)) }
    agents.forEach { it.start() }
  }

  fun startHttpServer(port: Int, host: String = "127.0.0.1") = runBlocking {
    httpServer = createServer(port, host) {
      routing {
        driverRoutes(driver)
        assignerRoutes(assigner)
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
