package org.jetbrains.ifed.driver.core

import io.mockk.slot
import io.mockk.verify
import io.temporal.api.enums.v1.IndexedValueType
import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowStub
import io.temporal.testing.TestWorkflowEnvironment
import io.temporal.testing.TestWorkflowExtension
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.assigner.api.http.AgentProposal
import org.jetbrains.ifed.assigner.api.http.AgentSubmission
import org.jetbrains.ifed.driver.api.http.Computation
import org.jetbrains.ifed.driver.api.http.ComputationPolicy
import org.jetbrains.ifed.driver.api.http.FederatedIteration
import org.jetbrains.ifed.driver.api.http.FederatedIterationResult
import org.jetbrains.ifed.driver.api.temporal.Constants
import org.jetbrains.ifed.driver.api.temporal.FederatedIterationWorkflow
import org.jetbrains.ifed.driver.api.temporal.SearchAttrs
import org.jetbrains.ifed.engine.api.ComputationEngine
import org.jetbrains.ifed.engine.api.ExecutionEngineType
import org.jetbrains.ifed.executor.api.AggregationArgs
import org.jetbrains.ifed.executor.api.Constants.Companion.EXECUTION_TASK_QUEUE
import org.jetbrains.ifed.population.Population
import org.jetbrains.ifed.population.Version
import org.jetbrains.ifed.population.VersionRange
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.extension.RegisterExtension
import java.time.Duration
import java.util.concurrent.ExecutionException

class FederatedIterationWorkflowTest {
  private val executorMock = mockExecutionActivity()

  @RegisterExtension
  val testWorkflowExtension: TestWorkflowExtension = TestWorkflowExtension.newBuilder()
    .registerSearchAttribute(Constants.SA_ASSIGNABLE, IndexedValueType.INDEXED_VALUE_TYPE_BOOL)
    .registerSearchAttribute(Constants.SA_POPULATION, IndexedValueType.INDEXED_VALUE_TYPE_TEXT)
    .registerWorkflowImplementationTypes(FederatedIterationWorkflowImpl::class.java)
    .setDoNotStart(true)
    // for debug uncomment:
    // .setWorkerOptions(WorkerOptions.newBuilder().setDefaultDeadlockDetectionTimeout(60000).build())
    // .setUseTimeskipping(false)
    .build()

  fun isAssignable(workflow: FederatedIterationWorkflow): Boolean =
    WorkflowStub.fromTyped(workflow).describe().typedSearchAttributes.get(SearchAttrs.ASSIGNABLE) == true


  suspend fun waitUntilAssignable(workflow: FederatedIterationWorkflow) {
    while (!isAssignable(workflow)) {
      delay(100)
    }
  }

  @Test
  fun testParametersPassing(workflow: FederatedIterationWorkflow, testEnv: TestWorkflowEnvironment) = runTest {
    val worker = testEnv.newWorker(EXECUTION_TASK_QUEUE)
    worker.registerActivitiesImplementations(executorMock)
    testEnv.start()

    val iteration = FederatedIteration(
      taskId = "test-task",
      iterationNumber = 4,
      population = Population(
        name = "pop", cardinality = 1, version = VersionRange(
          Version(0, 0, 0),
          Version(0, 0, 0)
        )
      ),
      storage = ArtifactStorageSpec.Gcs(
        bucketName = "test-bucket",
        projectId = "",
        prefix = "",
        endpoint = "https://storage.googleapis.com"
      ),
      computation = Computation(
        engine = ComputationEngine(type = ExecutionEngineType.TFF),
        workDir = "work",
        serverPlan = ArtifactReference("plan.pb", ""),
        agentPlan = ArtifactReference("clientPlan.pb", ""),
        sourceCheckpoint = ArtifactReference("source/cp", ""),
        targetCheckpoint = "target/cp",
        heartbeatTimeout = Duration.ofSeconds(10),
        policy = ComputationPolicy(null, null),
      ),
    )

    val resultFuture = WorkflowClient.execute<FederatedIterationResult> { workflow.execute(iteration) }
    waitUntilAssignable(workflow)
    workflow.propose(AgentProposal("a1", "", 100))
    workflow.submit(AgentSubmission("a1", "", ""))

    val result = resultFuture.get()
    assertEquals("target/cp", result.targetCheckpoint.path)
    val captor = slot<AggregationArgs>()
    verify(exactly = 1) { executorMock.aggregate(capture(captor)) }
    captor.captured.let {
      assertEquals("test-task", it.taskId)
      assertEquals(4, it.iterationNumber)
      assertEquals(1, it.sourceCheckpoints.refs.size)
      assertEquals("a1/checkpoint", it.sourceCheckpoints.refs[0].path)
      assertEquals("target/cp", it.targetCheckpoint)
      assertEquals("plan.pb", it.plan.path)
      assertEquals(ExecutionEngineType.TFF, it.engine.type)
    }

    val populationSA = WorkflowStub.fromTyped(workflow).describe().typedSearchAttributes.get(SearchAttrs.POPULATION)
    assertEquals("pop", populationSA)
  }

  @Test
  fun testMultipleAgents(workflow: FederatedIterationWorkflow, testEnv: TestWorkflowEnvironment) = runTest {
    val worker = testEnv.newWorker(EXECUTION_TASK_QUEUE)
    worker.registerActivitiesImplementations(executorMock)
    testEnv.start()

    val iteration = FederatedIteration(
      taskId = "",
      iterationNumber = 0,
      population = Population(
        name = "", cardinality = 2, version = VersionRange(Version(0, 0, 0), Version(0, 0, 0))
      ),
      storage = ArtifactStorageSpec.InPath,
      computation = Computation(
        engine = ComputationEngine(),
        workDir = "",
        serverPlan = ArtifactReference("", ""),
        agentPlan = ArtifactReference("", ""),
        sourceCheckpoint = ArtifactReference("", ""),
        targetCheckpoint = "",
        heartbeatTimeout = Duration.ofSeconds(10),
        policy = ComputationPolicy(null, null),
      )
    )
    val resultFuture = WorkflowClient.execute<FederatedIterationResult> { workflow.execute(iteration) }
    waitUntilAssignable(workflow)
    workflow.propose(AgentProposal("a1", "", 100))
    workflow.propose(AgentProposal("a2", "", 100))
    workflow.submit(AgentSubmission("a1", "", ""))
    workflow.submit(AgentSubmission("a2", "", ""))

    resultFuture.get()
    val captor = slot<AggregationArgs>()
    verify(exactly = 1) { executorMock.aggregate(capture(captor)) }
    captor.captured.let {
      assertEquals(2, it.sourceCheckpoints.refs.size)
      assertEquals("a1/checkpoint", it.sourceCheckpoints.refs[0].path)
      assertEquals("a2/checkpoint", it.sourceCheckpoints.refs[1].path)
    }
  }

  @Test
  fun testFirstWinner(workflow: FederatedIterationWorkflow, testEnv: TestWorkflowEnvironment) = runTest {
    val worker = testEnv.newWorker(EXECUTION_TASK_QUEUE)
    worker.registerActivitiesImplementations(executorMock)
    testEnv.start()

    val iteration = FederatedIteration(
      taskId = "",
      iterationNumber = 0,
      population = Population(
        name = "", cardinality = 1, version = VersionRange(Version(0, 0, 0), Version(0, 0, 0))
      ),
      storage = ArtifactStorageSpec.InPath,
      computation = Computation(
        engine = ComputationEngine(),
        workDir = "",
        serverPlan = ArtifactReference("", ""),
        agentPlan = ArtifactReference("", ""),
        sourceCheckpoint = ArtifactReference("", ""),
        targetCheckpoint = "",
        heartbeatTimeout = Duration.ofSeconds(10),
        policy = ComputationPolicy(null, null),
      )
    )

    val resultFuture = WorkflowClient.execute<FederatedIterationResult> { workflow.execute(iteration) }
    waitUntilAssignable(workflow)
    workflow.propose(AgentProposal("a1", "", 100))
    workflow.propose(AgentProposal("a2", "", 100))
    workflow.submit(AgentSubmission("a1", "", ""))
    workflow.submit(AgentSubmission("a2", "", ""))
    resultFuture.get()
    val captor = slot<AggregationArgs>()
    verify(exactly = 1) { executorMock.aggregate(capture(captor)) }
    captor.captured.let {
      assertEquals(1, it.sourceCheckpoints.refs.size)
      assertEquals("a1/checkpoint", it.sourceCheckpoints.refs[0].path)
    }
  }

  @Test
  fun testAgentTask(workflow: FederatedIterationWorkflow, testEnv: TestWorkflowEnvironment) {
    val worker = testEnv.newWorker(EXECUTION_TASK_QUEUE)
    worker.registerActivitiesImplementations(executorMock)
    testEnv.start()

    val iteration = FederatedIteration(
      taskId = "",
      iterationNumber = 0,
      population = Population(
        name = "", cardinality = 1, version = VersionRange(Version(0, 0, 0), Version(0, 0, 0))
      ),
      storage = ArtifactStorageSpec.InPath,
      computation = Computation(
        engine = ComputationEngine(type = ExecutionEngineType.TFF),
        workDir = "work",
        serverPlan = ArtifactReference("", ""),
        agentPlan = ArtifactReference("clientPlan.pb", ""),
        sourceCheckpoint = ArtifactReference("", ""),
        targetCheckpoint = "",
        heartbeatTimeout = Duration.ofSeconds(10),
        policy = ComputationPolicy(null, null),
      )
    )

    val resultFuture = WorkflowClient.execute<FederatedIterationResult> { workflow.execute(iteration) }
    testEnv.sleep(Duration.ofSeconds(1))
    val agentTask = workflow.agentTask("agent-1")
    assertEquals("work/agent.ckpt", agentTask.sourceCheckpoint.path)
    assertEquals("work/agent-1/checkpoint", agentTask.targetCheckpoint)
    assertEquals("work/agent_plan.pb", agentTask.plan.path)
    assertEquals(ExecutionEngineType.TFF, agentTask.engine.type)
    assertThrows<ExecutionException> { resultFuture.get() }
  }
}
