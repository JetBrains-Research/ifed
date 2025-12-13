package org.jetbrains.ifed.tool

import io.temporal.api.enums.v1.WorkflowExecutionStatus
import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowOptions
import io.temporal.client.WorkflowStub
import io.temporal.testing.TestWorkflowEnvironment
import io.temporal.worker.Worker
import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.agent.core.*
import org.jetbrains.ifed.agent.hive.AgentConfig
import org.jetbrains.ifed.assigner.api.temporal.Constants.Companion.ASSIGNMENT_TASK_QUEUE
import org.jetbrains.ifed.assigner.core.AgentSessionWorkflowImpl
import org.jetbrains.ifed.assigner.core.AssignerCoreV2
import org.jetbrains.ifed.assigner.core.AssignerCoreV2Context
import org.jetbrains.ifed.dataset.api.DatasetRecord
import org.jetbrains.ifed.dataset.api.DatasetReference
import org.jetbrains.ifed.dataset.api.RetentionPolicy
import org.jetbrains.ifed.dataset.chronicleQueue.ChronicleQueueDatasetStorage
import org.jetbrains.ifed.dataset.chronicleQueue.ChronicleQueueDatasetStorageContext
import org.jetbrains.ifed.driver.api.http.DriverApi
import org.jetbrains.ifed.driver.api.http.FederatedTask
import org.jetbrains.ifed.driver.api.http.FederatedTaskResult
import org.jetbrains.ifed.driver.api.http.FederatedTaskStatus
import org.jetbrains.ifed.driver.api.temporal.Constants.Companion.DRIVER_TASK_QUEUE
import org.jetbrains.ifed.driver.api.temporal.FederatedTaskWorkflow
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
  private val tmpDir: Path,
  private val agentConfigs: List<AgentConfig> = emptyList()
) : DriverApi, AutoCloseable {
  companion object {
    private val log = LoggerFactory.getLogger(Simulator::class.java)
  }

  private val temporal: TestWorkflowEnvironment = TestWorkflowEnvironment.newInstance()
  private val workflowClient = temporal.workflowClient
  private val driverWorker: Worker = temporal.newWorker(DRIVER_TASK_QUEUE)
  private val assignerContext = AssignerCoreV2Context(
    agentPollInterval = Duration.ofSeconds(5),
    contributionSizeLimitMb = 100
  )
  private val assignerWorker: Worker = temporal.newWorker(ASSIGNMENT_TASK_QUEUE)
  private val assignerCore: AssignerCoreV2 = AssignerCoreV2(assignerContext, workflowClient)
  private val executorWorker: Worker = temporal.newWorker(EXECUTION_TASK_QUEUE)
  private val executorEngine = ServerEngineContext(tmpDir = tmpDir)
  private val agentRuntimes: MutableList<AgentRuntime> = mutableListOf()

  init {
    driverWorker.registerWorkflowImplementationTypes(
      FederatedTaskWorkflowImpl::class.java,
      FederatedIterationWorkflowImpl::class.java
    )
    assignerWorker.registerWorkflowImplementationTypes(AgentSessionWorkflowImpl::class.java)
    executorWorker.registerActivitiesImplementations(
      ExecutionActivityImpl(executorEngine)
    )
    agentConfigs.forEach { config ->
      val agentRuntime = createAgentRuntime(config)
      agentRuntimes.add(agentRuntime)
    }
    log.info("Simulator initialized with ${agentRuntimes.size} agents")
  }

  fun start() {
    log.info("Starting simulator...")
    temporal.start()
    runBlocking {
      agentRuntimes.forEach { it.start() }
    }
    log.info("Simulator started")
  }

  override suspend fun createTask(task: FederatedTask): FederatedTaskStatus {
    val workflow = workflowClient.newWorkflowStub(
      FederatedTaskWorkflow::class.java,
      WorkflowOptions.newBuilder()
        .setTaskQueue(DRIVER_TASK_QUEUE)
        .build()
    )
    WorkflowClient.start(workflow::execute, task)
    val taskId = WorkflowStub.fromTyped(workflow).execution.workflowId
    return FederatedTaskStatus(taskId = taskId, result = null, error = null)
  }

  override suspend fun getTaskStatus(taskId: String): FederatedTaskStatus {
    val stub = workflowClient.newUntypedWorkflowStub(taskId)
    val description = stub.describe()
    return when (description.status) {
      WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_RUNNING,
      WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_CONTINUED_AS_NEW -> {
        FederatedTaskStatus(taskId = taskId, result = null, error = null)
      }
      WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_COMPLETED -> {
        try {
          val result = stub.getResult(FederatedTaskResult::class.java)
          FederatedTaskStatus(taskId = taskId, result = result, error = null)
        } catch (e: Exception) {
          FederatedTaskStatus(taskId = taskId, result = null, error = e.message)
        }
      }
      else -> {
        FederatedTaskStatus(taskId = taskId, result = null, error = "Workflow status: ${description.status}")
      }
    }
  }

  private fun createAgentRuntime(config: AgentConfig): AgentRuntime {
    val cacheDir = tmpDir
      .resolve("agents")
      .resolve(config.population)
      .resolve(config.version.toString())
      .resolve("cache")
      .createDirectories()
    val appDir = cacheDir.resolve("apps").createDirectories()
    val datasets = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(appDir, 100))
    runBlocking {
      config.apps.forEach { app ->
        app.datasets.forEach { dataset ->
          val datasetRef = DatasetReference(app.name, dataset.name)
          datasets.openToWrite(datasetRef, RetentionPolicy()).use { writer ->
            dataset.data.forEach { writer.write(DatasetRecord(it)) }
          }
        }
      }
    }
    val executor = TaskExecutor(cacheDir.resolve("executor"), datasets)
    val history = ChronicleQueueTaskHistory(cacheDir.resolve("history"))
    val supervisor = SystemLoadDetectorNoOp()
    val runtimeContext = AgentRuntimeV2Context(
      population = config.population,
      version = config.version,
      retryDelay = Duration.ofSeconds(5)
    )
    return AgentRuntimeV2(runtimeContext, assignerCore, executor, history, datasets, supervisor)
  }

  override fun close() {
    log.info("Stopping simulator...")
    runBlocking {
      agentRuntimes.forEach { it.stop() }
    }
    temporal.close()
    log.info("Simulator stopped")
  }
}
