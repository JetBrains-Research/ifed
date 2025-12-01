import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowOptions
import io.temporal.testing.TestWorkflowEnvironment
import io.temporal.worker.Worker
import io.temporal.workflow.DynamicSignalHandler
import io.temporal.workflow.Workflow
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.driver.api.*
import io.mockk.every
import io.mockk.mockk
import org.jetbrains.ifed.assigner.api.http.AgentTask
import org.jetbrains.ifed.assigner.api.http.JobResultProposal
import org.jetbrains.ifed.assigner.api.http.JobResultUpload
import org.jetbrains.ifed.driver.api.http.FederatedIteration
import org.jetbrains.ifed.driver.api.http.FederatedIterationResult
import org.jetbrains.ifed.driver.api.temporal.AgentSubmission
import org.jetbrains.ifed.driver.api.temporal.FederatedIterationWorkflow
import java.lang.AutoCloseable
import java.util.concurrent.CompletableFuture

private class FederatedIterationWorkflowMockThunk(val mock: FederatedIterationWorkflow) : FederatedIterationWorkflow {
  var unblock = false

  init {
    Workflow.registerListener(DynamicSignalHandler { signalName, _ -> unblock = signalName == "unblock" })
    every { mock.execute(any()) } answers {
      val iteration = firstArg<FederatedIteration>()
      FederatedIterationResult(targetCheckpoint = ArtifactReference(path = iteration.computation.targetCheckpoint, ""))
    }
  }

  override fun execute(iteration: FederatedIteration): FederatedIterationResult {
    val result = mock.execute(iteration)
    Workflow.await { unblock }
    return result
  }

  override fun submitAgent(submission: AgentSubmission) = mock.submitAgent(submission)
  override fun proposeAgent(proposal: JobResultProposal) {
    TODO("Not yet implemented")
  }

  override fun agentTask(agentId: String): AgentTask = mock.agentTask(agentId)
  override fun agentJobUpload(jobId: String): JobResultUpload {
    TODO("Not yet implemented")
  }
}

class FederatedIterationBackground(
  val iterationIds: Set<String>,
  worker: Worker,
  val testEnv: TestWorkflowEnvironment,
) : AutoCloseable {
  val mock: FederatedIterationWorkflow = mockk(relaxed = true)
  val pending = mutableSetOf<CompletableFuture<FederatedIterationResult>>()

  init {
    worker.registerWorkflowImplementationFactory(FederatedIterationWorkflow::class.java) {
      FederatedIterationWorkflowMockThunk(mock)
    }

    testEnv.start()
    iterationIds.forEach { iterationId ->
      val workflow = testEnv.workflowClient.newWorkflowStub(
        FederatedIterationWorkflow::class.java,
        WorkflowOptions.newBuilder()
          .setTaskQueue(worker.taskQueue)
          .setWorkflowId(iterationId)
          .build()
      )

      val future = WorkflowClient.execute<FederatedIterationResult> {
        workflow.execute(FederatedIteration().copy(storage = ArtifactStorageSpec.InPath))
      }

      pending.add(future)
    }
  }

  override fun close() {
    iterationIds.forEach {
      try {
        testEnv.workflowClient.newUntypedWorkflowStub(it).signal("unblock")
      } catch (_: Exception) {
      }
    }

    try {
      pending.forEach { it.get() }
    } catch (_: Exception) {
    }
  }
}
