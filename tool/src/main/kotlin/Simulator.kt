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
import kotlin.io.path.createDirectories

class Simulator(
  private val workDir: Path,
  private val agentConfigs: List<AgentConfig> = emptyList()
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

  fun start() = runBlocking {
    log.info("Initializing worker...")
    driverWorker.registerWorkflowImplementationTypes(
      FederatedTaskWorkflowImpl::class.java,
      FederatedIterationWorkflowImpl::class.java
    )

    assignerWorker.registerWorkflowImplementationTypes(AgentSessionWorkflowImpl::class.java)
    executorWorker.registerActivitiesImplementations(ExecutionActivityImpl(ServerEngineContext(workDir.resolve("exec"))))
    log.info("Simulator initialized with ${agents.size} agents")
    log.info("Starting temporal environment...")
    temporal.start()
    log.info("Starting agents...")
    agentConfigs.forEachIndexed { index, config -> agents.add(createAgent(config, index)) }
    agents.forEach { it.start() }
    log.info("Simulator started")
  }

  override suspend fun createTask(task: FederatedTask): FederatedTaskStatus = driver.createTask(task)
  override suspend fun getTaskStatus(taskId: String): FederatedTaskStatus = driver.getTaskStatus(taskId)

  private suspend fun createAgent(config: AgentConfig, index: Int): AgentRuntime {
    val cacheDir = workDir.resolve("agents-$index").createDirectories()
    return hive.createAgentRuntimeV2(config, assigner, cacheDir)
  }

  override fun close() {
    log.info("Stopping simulator...")
    runBlocking {
      agents.forEach { it.stop() }
    }
    temporal.close()
    log.info("Simulator stopped")
    workDir.toFile().deleteRecursively()
  }
}
