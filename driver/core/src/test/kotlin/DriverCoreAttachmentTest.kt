package org.jetbrains.ifed.driver.core

import io.temporal.client.WorkflowNotFoundException
import io.temporal.testing.TestWorkflowEnvironment
import io.temporal.testing.TestWorkflowExtension
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.common.types.AssignSeparationPolicy
import org.jetbrains.ifed.common.types.ComputationPolicy
import org.jetbrains.ifed.common.types.Requirements
import org.jetbrains.ifed.driver.api.http.Computation
import org.jetbrains.ifed.driver.api.http.FederatedIterationSpec
import org.jetbrains.ifed.driver.api.http.FederatedTask
import org.jetbrains.ifed.engine.api.common.ComputationEngine
import org.jetbrains.ifed.population.Population
import org.jetbrains.ifed.population.VersionRange
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import java.nio.file.Path
import java.time.Duration

class DriverCoreAttachmentTest {
  @RegisterExtension
  val environment: TestWorkflowExtension = TestWorkflowExtension.newBuilder()
    .registerWorkflowImplementationTypes(FederatedTaskWorkflowImpl::class.java)
    .setDoNotStart(true)
    .build()

  private fun task() = FederatedTask(
    Population("test", 1, VersionRange.of("*")),
    Computation(ComputationEngine(), "work", ArtifactReference("server.pt", "plan"),
      ArtifactReference("agent.pt", "agent"), ArtifactReference("initial.pt", "initial"),
      ComputationPolicy(emptyList(), AssignSeparationPolicy(0), Requirements())),
    0L,
  )

  @Test
  fun `driver attaches and continues from a canonical reference`(
    testEnv: TestWorkflowEnvironment,
  ) = runTest {
    val worker = testEnv.newWorker(org.jetbrains.ifed.driver.api.temporal.Constants.DRIVER_TASK_QUEUE)
    worker.registerWorkflowImplementationTypes(FederatedTaskWorkflowImpl::class.java)
    mockFederatedIterationWorkflow(worker)
    testEnv.start()
    DriverCore(testEnv.workflowClient, ArtifactStorageSpec.Fs(Path.of("/tmp"))).use { core ->
      val created = core.createTask(task())
      val initial = core.getTaskAttachment(created.taskId)
      assertEquals(task().computation.sourceState, initial.currentState)
      assertEquals(task().computation.sourceState?.path, initial.currentStatePath)
      assertNull(initial.iteration)
      core.createIteration(created.taskId, FederatedIterationSpec(0,
        ArtifactReference(initial.currentStatePath!!, initial.currentState!!.checksum)))
      testEnv.sleep(Duration.ofSeconds(1))
      val finished = core.getTaskAttachment(created.taskId)
      assertEquals(1L, finished.completedIteration)
      assertEquals(finished.currentStatePath, finished.iteration?.targetReference?.path)
      assertEquals(finished.currentState?.checksum, finished.iteration?.targetReference?.checksum)
      core.createIteration(created.taskId, FederatedIterationSpec(1,
        ArtifactReference(finished.currentStatePath!!, finished.currentState!!.checksum)))
      testEnv.sleep(Duration.ofSeconds(1))
      assertEquals(2L, core.getTaskAttachment(created.taskId).completedIteration)
      core.abortTask(created.taskId, false)
    }
  }

  @Test
  fun `missing task attachment is not found`(testEnv: TestWorkflowEnvironment) = runTest {
    testEnv.start()
    DriverCore(testEnv.workflowClient, ArtifactStorageSpec.Fs(Path.of("/tmp"))).use { core ->
      assertThrows(WorkflowNotFoundException::class.java) {
        kotlinx.coroutines.runBlocking { core.getTaskAttachment("missing") }
      }
    }
  }
}
