package org.jetbrains.ifed.tool

import org.jetbrains.ifed.engine.sandbox.pool.SubProcessWorkerRuntimeConfig
import org.jetbrains.ifed.engine.sandbox.pool.WorkerPoolConfig
import io.temporal.client.WorkflowClient
import io.temporal.worker.Worker
import io.temporal.worker.WorkerFactory
import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.agent.core.AgentRuntime
import org.jetbrains.ifed.agent.hive.AgentConfig
import org.jetbrains.ifed.agent.hive.AgentHiveControl
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.assigner.api.temporal.Constants.Companion.ASSIGNMENT_TASK_QUEUE
import org.jetbrains.ifed.assigner.core.AgentSessionWorkflowImpl
import org.jetbrains.ifed.assigner.core.AssignerCore
import org.jetbrains.ifed.assigner.core.AssignerCoreContext
import org.jetbrains.ifed.driver.api.http.DriverApi
import org.jetbrains.ifed.driver.api.http.FederatedTask
import org.jetbrains.ifed.driver.api.http.FederatedTaskStatus
import org.jetbrains.ifed.driver.api.temporal.Constants.Companion.DRIVER_TASK_QUEUE
import org.jetbrains.ifed.driver.core.DriverCore
import org.jetbrains.ifed.driver.core.FederatedIterationWorkflowImpl
import org.jetbrains.ifed.driver.core.FederatedTaskWorkflowImpl
import org.jetbrains.ifed.engine.factory.sandbox.server.SandboxServerEngineConfig
import org.jetbrains.ifed.engine.sandbox.isolation.api.IsolationConfig
import org.jetbrains.ifed.engine.factory.sandbox.server.SandboxServerEngineFactory
import org.jetbrains.ifed.executor.api.Constants.Companion.EXECUTION_TASK_QUEUE
import org.jetbrains.ifed.executor.core.ExecutionActivityImpl
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories

class Simulator(
  private val workDir: Path,
  private val agentConfigs: List<AgentConfig> = emptyList()
) : DriverApi, AutoCloseable {
  companion object {
    private val log = LoggerFactory.getLogger(Simulator::class.java)
  }

  private val execDir = workDir.resolve("exec")
  private val engineFactory = SandboxServerEngineFactory(
    SandboxServerEngineConfig(
      runtime = SubProcessWorkerRuntimeConfig(),
      pool = WorkerPoolConfig(workerCount = 1, idleTimeout = Duration.ofMinutes(1)),
      isolation = IsolationConfig(
        memoryLimitMb = 512,
        cpuLimit = 1,
      ),
    )
  )

  private val embeddedServer: EmbeddedTemporalServer = EmbeddedTemporalServer()
  private val workflowClient: WorkflowClient = embeddedServer.workflowClient
  private val workerFactory: WorkerFactory = WorkerFactory.newInstance(workflowClient)
  private val driverWorker: Worker = workerFactory.newWorker(DRIVER_TASK_QUEUE)
  private val assignerWorker: Worker = workerFactory.newWorker(ASSIGNMENT_TASK_QUEUE)
  private val executorWorker: Worker = workerFactory.newWorker(EXECUTION_TASK_QUEUE)

  private val agents: MutableList<AgentRuntime> = mutableListOf()
  private val storageSpec = ArtifactStorageSpec.Fs(workDir)
  private val driver = DriverCore(workflowClient, storageSpec)
  private val assigner: AssignerCore = AssignerCore(
    AssignerCoreContext(
      agentPollInterval = Duration.ofSeconds(5),
      contributionSizeLimitMb = 100,
      accessTtl = Duration.ofMinutes(15)
    ), workflowClient
  )
  private val hive = AgentHiveControl()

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

  override suspend fun createTask(task: FederatedTask): FederatedTaskStatus = driver.createTask(task)
  override suspend fun getTaskStatus(taskId: String): FederatedTaskStatus = driver.getTaskStatus(taskId)
  override suspend fun getUploads(targets: List<String>) = driver.getUploads(targets)

  private suspend fun createAgent(config: AgentConfig, index: Int): AgentRuntime {
    val cacheDir = workDir.resolve("agents-$index").createDirectories()
    return hive.createAgentRuntimeV2(config, assigner, cacheDir)
  }

  override fun close() = runBlocking {
    log.info("Stop simulation")
    try {
      agents.forEach { it.stop() }
    } catch (e: Exception) {
      log.warn("Error during agent stop: ${e.message}")
    }

    driver.close()
    try {
      workerFactory.shutdownNow()
      workerFactory.awaitTermination(5, TimeUnit.SECONDS)
    } catch (e: Exception) {
      log.warn("Error during worker shutdown: ${e.message}")
    }

    embeddedServer.close()
    engineFactory.close()
  }
}
