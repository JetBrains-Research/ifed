package org.jetbrains.ifed.driver.core

import io.mockk.slot
import io.mockk.verify
import io.temporal.client.WorkflowStub
import io.temporal.testing.TestWorkflowEnvironment
import io.temporal.testing.TestWorkflowExtension
import io.temporal.worker.Worker
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.driver.api.http.Computation
import org.jetbrains.ifed.driver.api.http.ComputationPolicy
import org.jetbrains.ifed.driver.api.http.FederatedIteration
import org.jetbrains.ifed.driver.api.http.FederatedTask
import org.jetbrains.ifed.driver.api.temporal.FederatedTaskWorkflow
import org.jetbrains.ifed.population.Population
import org.jetbrains.ifed.population.Version
import org.jetbrains.ifed.population.VersionRange
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension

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
      sourceCheckpoint = "source",
      targetCheckpoint = "target",
      iterationCount = 1,
      population = "population",
      serverPlan = "plan"
    )

    val result = workflow.execute(task)
    assertEquals("target", result.targetCheckpoint.path)

    val captor = slot<FederatedIteration>()
    verify(exactly = 1) { iterationMock.execute(capture(captor)) }

    val w = WorkflowStub.fromTyped(workflow).execution.workflowId
    captor.captured.let {
      assertEquals("population", it.population.name)
      assertEquals("plan", it.computation.serverPlan.path)
      assertEquals("source", it.computation.sourceCheckpoint.path)
      assertEquals("/tmp/federated/$w/1", it.computation.workDir)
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
      sourceCheckpoint = "source",
      targetCheckpoint = "target",
      iterationCount = 2,
    )

    val result = workflow.execute(task)
    assertEquals("target", result.targetCheckpoint.path)
    val capturedIterations = mutableListOf<FederatedIteration>()
    verify(exactly = 2) { iterationMock.execute(capture(capturedIterations)) }

    val w = WorkflowStub.fromTyped(workflow).execution.workflowId
    capturedIterations[0].let {
      assertEquals("/tmp/federated/$w/1", it.computation.workDir)
      assertEquals("source", it.computation.sourceCheckpoint.path)
      assertEquals("/tmp/federated/$w/1/result.ckpt", it.computation.targetCheckpoint)
    }

    capturedIterations[1].let {
      assertEquals("/tmp/federated/$w/2", it.computation.workDir)
      assertEquals("/tmp/federated/$w/1/result.ckpt", it.computation.sourceCheckpoint.path)
      assertEquals("target", it.computation.targetCheckpoint)
    }
  }

  fun makeTask(
    sourceCheckpoint: String = "",
    targetCheckpoint: String = "",
    iterationCount: Long = 1,
    population: String = "",
    serverPlan: String = "",
  ) = FederatedTask(
    population = Population(
      name = population, cardinality = 0, version = VersionRange(Version(0, 0, 0), Version(0, 0, 0))
    ),
    computation = Computation(
      engine = org.jetbrains.ifed.engine.api.ComputationEngine(),
      workDir = "/tmp/federated",
      serverPlan = ArtifactReference(serverPlan, ""),
      agentPlan = ArtifactReference("", ""),
      sourceCheckpoint = ArtifactReference(sourceCheckpoint, ""),
      targetCheckpoint = targetCheckpoint,
      heartbeatTimeout = java.time.Duration.ZERO,
      policy = ComputationPolicy(null, null),
      argDatasets = emptyMap()
    ),
    iterationCount = iterationCount,
    storage = ArtifactStorageSpec.InPath
  )
}
