package org.jetbrains.ifed.tool

import io.temporal.testing.TestWorkflowEnvironment
import io.temporal.worker.Worker
import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.agent.core.AgentRuntime
import org.jetbrains.ifed.agent.hive.AgentConfig
import org.jetbrains.ifed.agent.hive.AgentHiveControl
import org.jetbrains.ifed.assigner.api.temporal.Constants.Companion.ASSIGNMENT_TASK_QUEUE
import org.jetbrains.ifed.assigner.core.AgentSessionWorkflowImpl
import org.jetbrains.ifed.assigner.core.AssignerCoreV2
import org.jetbrains.ifed.assigner.core.AssignerCoreV2Context
import org.jetbrains.ifed.driver.api.http.DriverApi
import org.jetbrains.ifed.driver.api.http.FederatedTask
import org.jetbrains.ifed.driver.api.http.FederatedTaskStatus
import org.jetbrains.ifed.driver.api.temporal.Constants.Companion.DRIVER_TASK_QUEUE
import org.jetbrains.ifed.driver.core.DriverCore
import org.jetbrains.ifed.driver.core.FederatedIterationWorkflowImpl
import org.jetbrains.ifed.driver.core.FederatedTaskWorkflowImpl
import org.jetbrains.ifed.executor.api.Constants.Companion.EXECUTION_TASK_QUEUE
import org.jetbrains.ifed.executor.core.ExecutionActivityImpl
import org.jetbrains.ifed.executor.core.ServerEngineContext
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.time.Duration
import java.util.*
import kotlin.io.path.createDirectories

class Simulator(
  private val tmpDir: Path,
  agentConfigs: List<AgentConfig> = emptyList()
) : DriverApi, AutoCloseable {
  companion object {
    private val log = LoggerFactory.getLogger(Simulator::class.java)
  }

  private val temporal: TestWorkflowEnvironment = TestWorkflowEnvironment.newInstance()
  private val workflowClient = temporal.workflowClient
  private val driverWorker: Worker = temporal.newWorker(DRIVER_TASK_QUEUE)
  private val assignerWorker: Worker = temporal.newWorker(ASSIGNMENT_TASK_QUEUE)
  private val executorWorker: Worker = temporal.newWorker(EXECUTION_TASK_QUEUE)

  private val agents: MutableList<AgentRuntime> = mutableListOf()
  private val driver = DriverCore(workflowClient)
  private val assigner: AssignerCoreV2 = AssignerCoreV2(
    AssignerCoreV2Context(
      agentPollInterval = Duration.ofSeconds(5),
      contributionSizeLimitMb = 100
    ), workflowClient
  )
  private val hive = AgentHiveControl()

  init {
    driverWorker.registerWorkflowImplementationTypes(
      FederatedTaskWorkflowImpl::class.java,
      FederatedIterationWorkflowImpl::class.java
    )

    assignerWorker.registerWorkflowImplementationTypes(AgentSessionWorkflowImpl::class.java)
    executorWorker.registerActivitiesImplementations(ExecutionActivityImpl(ServerEngineContext(tmpDir = tmpDir)))
    agentConfigs.forEach { config ->
      val agentRuntime = createAgent(config)
      agents.add(agentRuntime)
    }
    log.info("Simulator initialized with ${agents.size} agents")
  }

  fun start() {
    log.info("Starting simulator...")
    temporal.start()
    runBlocking {
      agents.forEach { it.start() }
    }
    log.info("Simulator started")
  }

  override suspend fun createTask(task: FederatedTask): FederatedTaskStatus = driver.createTask(task)
  override suspend fun getTaskStatus(taskId: String): FederatedTaskStatus = driver.getTaskStatus(taskId)

  private fun createAgent(config: AgentConfig): AgentRuntime {
    val cacheDir = tmpDir
      .resolve("agents")
      .resolve(config.population)
      .resolve(config.version)
      .resolve(UUID.randomUUID().toString())
      .createDirectories()
    return runBlocking {
      hive.createAgentRuntimeV2(config, assigner, cacheDir)
    }
  }

  override fun close() {
    log.info("Stopping simulator...")
    runBlocking {
      agents.forEach { it.stop() }
    }
    temporal.close()
    log.info("Simulator stopped")
    tmpDir.toFile().deleteRecursively()
  }
}
