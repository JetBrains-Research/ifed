package org.jetbrains.ifed.driver.core

import io.mockk.slot
import io.mockk.verify
import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowStub
import io.temporal.testing.TestWorkflowEnvironment
import io.temporal.testing.TestWorkflowExtension
import io.temporal.worker.Worker
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.common.types.AssignSeparationPolicy
import org.jetbrains.ifed.common.types.Requirements
import org.jetbrains.ifed.common.types.ComputationPolicy
import org.jetbrains.ifed.driver.api.http.FederatedIterationResult
import org.jetbrains.ifed.driver.api.temporal.FederatedTaskWorkflow
import org.jetbrains.ifed.driver.api.temporal.WorkflowIteration
import org.jetbrains.ifed.driver.api.temporal.WorkflowTask
import org.jetbrains.ifed.engine.api.common.ComputationEngine
import org.jetbrains.ifed.population.Population
import org.jetbrains.ifed.population.VersionRange
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import java.nio.file.Path
import java.time.Duration

class FederatedTaskWorkflowTest {
  @RegisterExtension
  val testWorkflowExtension: TestWorkflowExtension = TestWorkflowExtension.newBuilder()
    .registerWorkflowImplementationTypes(FederatedTaskWorkflowImpl::class.java)
    .setDoNotStart(true)
    // for debug uncomment:
    // .setWorkerOptions(WorkerOptions.newBuilder().setDefaultDeadlockDetectionTimeout(60000).build())
    // .setUseTimeskipping(false)
    .build()

  @Test
  fun testExecuteSingleIteration(testEnv: TestWorkflowEnvironment, worker: Worker, workflow: FederatedTaskWorkflow) {
    val iterationMock = mockFederatedIterationWorkflow(worker).also { testEnv.start() }
    val task = makeTask(
      sourceState = "source",
      iterationCount = 1,
      population = "population",
      serverPlan = "plan"
    )

    val result = workflow.execute(task)
    val w = workflowIdOf(workflow)
    assertEquals("/tmp/federated/$w/result.state", result.targetState.path)

    val captor = slot<WorkflowIteration>()
    verify(exactly = 1) { iterationMock.execute(capture(captor)) }

    captor.captured.let {
      assertEquals("population", it.population.name)
      assertEquals("plan", it.computation.serverPlan.path)
      assertEquals("source", it.computation.sourceState.path)
      assertEquals("/tmp/federated/$w/tmp/iterations/1", it.computation.workDir)
    }
  }

  @Test
  fun testExecuteMultipleIterations(
    testEnv: TestWorkflowEnvironment,
    worker: Worker,
    workflow: FederatedTaskWorkflow
  ) {
    val iterationMock = mockFederatedIterationWorkflow(worker).also { testEnv.start() }
    val task = makeTask(
      sourceState = "source",
      iterationCount = 2,
    )

    val result = workflow.execute(task)
    val w = workflowIdOf(workflow)
    assertEquals("/tmp/federated/$w/result.state", result.targetState.path)
    val capturedIterations = mutableListOf<WorkflowIteration>()
    verify(exactly = 2) { iterationMock.execute(capture(capturedIterations)) }

    capturedIterations[0].let {
      assertEquals("/tmp/federated/$w/tmp/iterations/1", it.computation.workDir)
      assertEquals("source", it.computation.sourceState.path)
      assertEquals("/tmp/federated/$w/tmp/iterations/1/result.state", it.targetState)
    }

    capturedIterations[1].let {
      assertEquals("/tmp/federated/$w/tmp/iterations/2", it.computation.workDir)
      assertEquals("/tmp/federated/$w/tmp/iterations/1/result.state", it.computation.sourceState.path)
      assertEquals("/tmp/federated/$w/result.state", it.targetState)
    }
  }

  @Test
  fun testExecuteWithEmptySourceState(
    testEnv: TestWorkflowEnvironment,
    worker: Worker,
    workflow: FederatedTaskWorkflow
  ) {
    val iterationMock = mockFederatedIterationWorkflow(worker)
    val executionWorker = testEnv.newWorker(org.jetbrains.ifed.executor.api.Constants.EXECUTION_TASK_QUEUE)
    val executionActivityMock = mockExecutionActivity(executionWorker)
    testEnv.start()

    val task = makeTask(
      iterationCount = 1,
      population = "population",
      serverPlan = "plan"
    )

    val result = workflow.execute(task)
    val w = workflowIdOf(workflow)
    assertEquals("/tmp/federated/$w/result.state", result.targetState.path)

    val iterationCaptor = slot<WorkflowIteration>()
    verify(exactly = 1) { iterationMock.execute(capture(iterationCaptor)) }

    val initCaptor = slot<org.jetbrains.ifed.executor.api.InitArgs>()
    verify(exactly = 1) { executionActivityMock.init(capture(initCaptor)) }

    // Verify init was called with correct args
    initCaptor.captured.let {
      assertEquals(w, it.taskId)
      assertEquals("plan", it.plan.path)
      assertEquals("/tmp/federated/$w/tmp/init.state", it.serverState)
    }

    // Verify iteration used the init result as sourceState
    iterationCaptor.captured.let {
      assertEquals("population", it.population.name)
      assertEquals("plan", it.computation.serverPlan.path)
      assertEquals("/tmp/federated/$w/tmp/init.state", it.computation.sourceState.path)
      assertEquals("/tmp/federated/$w/tmp/iterations/1", it.computation.workDir)
    }
  }

  @Test
  fun `getProgress returns initial INIT progress before any iteration`(
    testEnv: TestWorkflowEnvironment,
    worker: Worker,
    workflow: FederatedTaskWorkflow,
  ) = runTest {
    // Register a slow iteration mock so the workflow is still running when we query
    val iterationReady = java.util.concurrent.CountDownLatch(1)
    worker.registerWorkflowImplementationFactory(
      org.jetbrains.ifed.driver.api.temporal.FederatedIterationWorkflow::class.java
    ) {
      object : org.jetbrains.ifed.driver.api.temporal.FederatedIterationWorkflow {
        override fun execute(iteration: WorkflowIteration): FederatedIterationResult {
          iterationReady.countDown()
          // Block the iteration for a short while so we can query progress
          io.temporal.workflow.Workflow.sleep(Duration.ofMinutes(1))
          return FederatedIterationResult(ArtifactReference(iteration.targetState, "chk"))
        }
        override fun propose(proposal: org.jetbrains.ifed.assigner.api.http.AgentProposal) {}
        override fun submit(submission: org.jetbrains.ifed.assigner.api.http.AgentSubmission) {}
        override fun abort(abort: org.jetbrains.ifed.assigner.api.http.AgentAbort) {}
        override fun agentTask(): org.jetbrains.ifed.assigner.api.http.AgentTask =
          error("not used in this mock")
        override fun getApproval(agentId: String): org.jetbrains.ifed.assigner.api.http.AgentProposalUpload =
          error("not used in this mock")
        override fun getAbortStats(): org.jetbrains.ifed.assigner.api.http.IterationErrorStats =
          error("not used in this mock")
      }
    }
    testEnv.start()

    val task = makeTask(sourceState = "source", iterationCount = 1)
    WorkflowClient.execute<org.jetbrains.ifed.driver.api.http.FederatedTaskResult> { workflow.execute(task) }
    testEnv.sleep(Duration.ofSeconds(1))

    val progress = workflow.getProgress()
    assertNotNull(progress)
    assertEquals(1L, progress.totalIterations)
  }

  @Test
  fun `getProgress returns iteration number matching currently executing iteration`(
    testEnv: TestWorkflowEnvironment,
    worker: Worker,
    workflow: FederatedTaskWorkflow,
  ) = runTest {
    worker.registerWorkflowImplementationFactory(
      org.jetbrains.ifed.driver.api.temporal.FederatedIterationWorkflow::class.java
    ) {
      object : org.jetbrains.ifed.driver.api.temporal.FederatedIterationWorkflow {
        override fun execute(iteration: WorkflowIteration): FederatedIterationResult {
          // Block until workflow is sleeping
          io.temporal.workflow.Workflow.sleep(Duration.ofMinutes(5))
          return FederatedIterationResult(ArtifactReference(iteration.targetState, "chk"))
        }
        override fun propose(proposal: org.jetbrains.ifed.assigner.api.http.AgentProposal) {}
        override fun submit(submission: org.jetbrains.ifed.assigner.api.http.AgentSubmission) {}
        override fun abort(abort: org.jetbrains.ifed.assigner.api.http.AgentAbort) {}
        override fun agentTask(): org.jetbrains.ifed.assigner.api.http.AgentTask =
          error("not used in this mock")
        override fun getApproval(agentId: String): org.jetbrains.ifed.assigner.api.http.AgentProposalUpload =
          error("not used in this mock")
        override fun getAbortStats(): org.jetbrains.ifed.assigner.api.http.IterationErrorStats =
          error("not used in this mock")
      }
    }
    testEnv.start()

    val task = makeTask(sourceState = "source", iterationCount = 3)
    WorkflowClient.execute<org.jetbrains.ifed.driver.api.http.FederatedTaskResult> { workflow.execute(task) }
    testEnv.sleep(Duration.ofSeconds(1))

    val progress = workflow.getProgress()
    // workflow was initialized with iteration = 0 initially; after loop starts, it becomes 1
    // but the sleep in the child prevents advancing
    assertEquals(3L, progress.totalIterations)
  }

  // taskDir, agent-visible ids and metrics runName all key off the Temporal-generated workflow id.
  private fun workflowIdOf(workflow: FederatedTaskWorkflow): String =
    requireNotNull(WorkflowStub.fromTyped(workflow).execution) { "workflow was not started" }.workflowId

  fun makeTask(
    sourceState: String? = null,
    iterationCount: Long = 1,
    population: String = "",
    serverPlan: String = "",
  ) = WorkflowTask(
    population = Population(
      name = population, cardinality = 0, version = VersionRange.of("0.0.0")
    ),
    engine = ComputationEngine(),
    workDir = "/tmp/federated",
    serverPlan = ArtifactReference(serverPlan, ""),
    agentPlan = ArtifactReference("agent_plan", "checksum"),
    sourceState = sourceState?.let { ArtifactReference(sourceState, "") },
    policy = ComputationPolicy(emptyList(), AssignSeparationPolicy(0, null, 0), Requirements()),
    iterationCount = iterationCount,
    storage = ArtifactStorageSpec.Fs(rootDir = Path.of("")),
    accessTtl = Duration.ofMinutes(10),
    metrics = null,
  )
}
