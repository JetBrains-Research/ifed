package org.jetbrains.ifed.driver.core

import io.mockk.slot
import io.mockk.verify
import io.temporal.client.WorkflowStub
import io.temporal.testing.TestWorkflowEnvironment
import io.temporal.testing.TestWorkflowExtension
import io.temporal.worker.Worker
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.driver.api.http.AssignSeparationPolicy
import org.jetbrains.ifed.driver.api.http.ComputationPolicy
import org.jetbrains.ifed.driver.api.temporal.FederatedTaskWorkflow
import org.jetbrains.ifed.driver.api.temporal.WorkflowIteration
import org.jetbrains.ifed.driver.api.temporal.WorkflowStorage
import org.jetbrains.ifed.driver.api.temporal.WorkflowTask
import org.jetbrains.ifed.engine.api.ComputationEngine
import org.jetbrains.ifed.population.Population
import org.jetbrains.ifed.population.VersionRange
import org.junit.jupiter.api.Assertions.assertEquals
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
    val w = WorkflowStub.fromTyped(workflow).execution!!.workflowId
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
    val w = WorkflowStub.fromTyped(workflow).execution!!.workflowId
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
    val w = WorkflowStub.fromTyped(workflow).execution!!.workflowId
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
    agentPlan = ArtifactReference("", ""),
    sourceState = sourceState?.let { ArtifactReference(sourceState, "") },
    policy = ComputationPolicy(emptyList(), AssignSeparationPolicy(0)),
    iterationCount = iterationCount,
    storage = WorkflowStorage(
      ArtifactStorageSpec.Fs(rootDir = Path.of("")),
      ArtifactStorageSpec.Fs(rootDir = Path.of(""))
    ),
    accessTtl = Duration.ofMinutes(10),
  )
}
