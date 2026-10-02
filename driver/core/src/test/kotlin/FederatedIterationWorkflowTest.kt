package org.jetbrains.ifed.driver.core

import io.mockk.slot
import io.mockk.verify
import io.temporal.api.enums.v1.IndexedValueType
import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowQueryException
import io.temporal.client.WorkflowStub
import io.temporal.testing.TestWorkflowEnvironment
import io.temporal.testing.TestWorkflowExtension
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.assigner.api.http.AgentProposal
import org.jetbrains.ifed.assigner.api.http.AgentSubmission
import org.jetbrains.ifed.common.types.AssignSeparationPolicy
import org.jetbrains.ifed.common.types.Requirements
import org.jetbrains.ifed.common.types.ComputationPolicy
import org.jetbrains.ifed.driver.api.http.FederatedIterationResult
import org.jetbrains.ifed.driver.api.temporal.*
import org.jetbrains.ifed.engine.api.common.ComputationEngine
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.executor.api.AggregationArgs
import org.jetbrains.ifed.executor.api.Constants.Companion.EXECUTION_TASK_QUEUE
import org.jetbrains.ifed.population.Population
import org.jetbrains.ifed.population.VersionRange
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.extension.RegisterExtension
import java.nio.file.Path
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

    val iteration = makeIteration(
      iterationNumber = 4,
      serverPlan = "plan.pb",
      targetState = "target/cp",
      taskId = "test-task",
      population = "pop",
    )

    val resultFuture = WorkflowClient.execute<FederatedIterationResult> { workflow.execute(iteration) }
    waitUntilAssignable(workflow)
    workflow.propose(AgentProposal("a1", "", 100))
    workflow.submit(AgentSubmission("a1", "", ""))

    val result = resultFuture.get()
    assertEquals("target/cp", result.targetState.path)
    val captor = slot<AggregationArgs>()
    verify(exactly = 1) { executorMock.aggregate(capture(captor)) }
    captor.captured.let {
      assertEquals("test-task", it.taskId)
      assertEquals(4, it.iterationNumber)
      assertEquals(1, it.agentStates.refs.size)
      assertEquals("a1.state", it.agentStates.refs[0].path)
      assertEquals("target/cp", it.aggrState)
      assertEquals("plan.pb", it.plan.path)
      assertEquals(ExecutionEngineType.KOTLIN, it.engine.type)
    }

    val populationSA = WorkflowStub.fromTyped(workflow).describe().typedSearchAttributes.get(SearchAttrs.POPULATION)
    assertEquals("/pop", populationSA)
  }

  @Test
  fun testMultipleAgents(workflow: FederatedIterationWorkflow, testEnv: TestWorkflowEnvironment) = runTest {
    val worker = testEnv.newWorker(EXECUTION_TASK_QUEUE)
    worker.registerActivitiesImplementations(executorMock)
    testEnv.start()

    val iteration = makeIteration(cardinality = 2)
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
      assertEquals(2, it.agentStates.refs.size)
      assertEquals("a1.state", it.agentStates.refs[0].path)
      assertEquals("a2.state", it.agentStates.refs[1].path)
    }
  }

  @Test
  fun warningsCountOnlyAcceptedContributions(workflow: FederatedIterationWorkflow, testEnv: TestWorkflowEnvironment) = runTest {
    val worker = testEnv.newWorker(EXECUTION_TASK_QUEUE)
    worker.registerActivitiesImplementations(executorMock)
    testEnv.start()
    val warning = org.jetbrains.ifed.engine.api.common.ExecutionWarning(
      org.jetbrains.ifed.engine.api.common.WarningReason.MPS_PRECISION_REDUCED,
      org.jetbrains.ifed.engine.api.common.ExecutionStage.TRAINING, null)
    val future = WorkflowClient.execute<FederatedIterationResult> { workflow.execute(makeIteration(cardinality = 2)) }
    waitUntilAssignable(workflow)
    workflow.propose(AgentProposal("a1", "", 1))
    workflow.propose(AgentProposal("a2", "", 1))
    workflow.submit(AgentSubmission("declined", "", "", listOf(warning)))
    repeat(2) { workflow.submit(AgentSubmission("a1", "", "", listOf(warning, warning))) }
    workflow.submit(AgentSubmission("a2", "", "", listOf(warning)))
    future.get()
    val stats = workflow.getAbortStats()
    assertEquals(0, stats.totalReports)
    assertEquals(2, stats.warnings!!.single().count)
    assertEquals(warning, stats.warnings!!.single().warning)
  }

  @Test
  fun testFirstWinner(workflow: FederatedIterationWorkflow, testEnv: TestWorkflowEnvironment) = runTest {
    val worker = testEnv.newWorker(EXECUTION_TASK_QUEUE)
    worker.registerActivitiesImplementations(executorMock)
    testEnv.start()

    val iteration = makeIteration(cardinality = 1)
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
      assertEquals(1, it.agentStates.refs.size)
      assertEquals("a1.state", it.agentStates.refs[0].path)
    }
  }

  @Test
  fun testAgentTask(workflow: FederatedIterationWorkflow, testEnv: TestWorkflowEnvironment) {
    val worker = testEnv.newWorker(EXECUTION_TASK_QUEUE)
    worker.registerActivitiesImplementations(executorMock)
    testEnv.start()

    val iteration = makeIteration(cardinality = 1, workDir = "work")
    val resultFuture = WorkflowClient.execute<FederatedIterationResult> { workflow.execute(iteration) }
    testEnv.sleep(Duration.ofSeconds(1))
    val agentTask = workflow.agentTask()
    assertEquals("work/agent.state", agentTask.state.path)
    assertEquals("work/agent_plan.pb", agentTask.plan.path)
    assertEquals(ExecutionEngineType.KOTLIN, agentTask.engine.type)
    assertThrows<ExecutionException> { resultFuture.get() }
  }

  @Test
  fun testUnsafeAgentIdNeverBecomesAnUploadPath(
    workflow: FederatedIterationWorkflow,
    testEnv: TestWorkflowEnvironment
  ) = runTest {
    val worker = testEnv.newWorker(EXECUTION_TASK_QUEUE)
    worker.registerActivitiesImplementations(executorMock)
    testEnv.start()

    val iteration = makeIteration(cardinality = 1, workDir = "work")
    val resultFuture = WorkflowClient.execute<FederatedIterationResult> { workflow.execute(iteration) }
    waitUntilAssignable(workflow)

    assertThrows<WorkflowQueryException> { workflow.getApproval("../../other-task/result") }

    // dropped, so the iteration still waits for its one real proposal
    workflow.propose(AgentProposal("../../other-task/result", "", 100))
    workflow.submit(AgentSubmission("../../other-task/result", "", ""))
    workflow.propose(AgentProposal("a1", "", 100))
    workflow.submit(AgentSubmission("a1", "", ""))

    resultFuture.get()
    val captor = slot<AggregationArgs>()
    verify(exactly = 1) { executorMock.aggregate(capture(captor)) }
    captor.captured.let {
      assertEquals(1, it.agentStates.refs.size)
      assertEquals("a1.state", it.agentStates.refs[0].path)
    }
  }

  fun makeIteration(
    cardinality: Int = 1,
    iterationNumber: Long = 0,
    serverPlan: String = "",
    targetState: String = "",
    taskId: String = "",
    workDir: String = "",
    population: String = ""
  ) = WorkflowIteration(
    taskId = taskId,
    iterationNumber = iterationNumber,
    population = Population(
      name = population, cardinality = cardinality, version = VersionRange.of("0.0.0")
    ),
    storage = ArtifactStorageSpec.Fs(rootDir = Path.of("")),
    computation = WorkflowComputation(
      engine = ComputationEngine(type = ExecutionEngineType.KOTLIN),
      workDir = workDir,
      serverPlan = ArtifactReference(serverPlan, ""),
      agentPlan = ArtifactReference("work/agent_plan.pb", "checksum"),
      sourceState = ArtifactReference("", ""),
      policy = ComputationPolicy(emptyList(), AssignSeparationPolicy(0), Requirements()),
    ),
    targetState = targetState,
    accessTtl = Duration.ofMinutes(10),
    metrics = null,
  )
}
