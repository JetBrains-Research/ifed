import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowOptions
import io.temporal.testing.TestWorkflowEnvironment
import io.temporal.worker.Worker
import io.temporal.workflow.DynamicSignalHandler
import io.temporal.workflow.Workflow
import org.jetbrains.ifed.driver.api.*
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.lang.AutoCloseable
import java.util.concurrent.CompletableFuture

private class FederatedIterationWorkflowMockThunk(val mock: FederatedIterationWorkflow) : FederatedIterationWorkflow {
    var unblock = false

    init {
        Workflow.registerListener(DynamicSignalHandler { signalName, _ -> unblock = signalName == "unblock" })
        whenever(mock.execute(any())).thenAnswer { invocation ->
            val iteration = invocation.getArgument<FederatedIteration>(0)
            FederatedIterationResult(targetCheckpoint = iteration.computation.targetCheckpoint)
        }
    }

    override fun execute(iteration: FederatedIteration): FederatedIterationResult {
        val result = mock.execute(iteration)
        Workflow.await { unblock }
        return result
    }

    override fun assignAgent(agent: AssignedAgent) = mock.assignAgent(agent)
    override fun submitAgent(submission: AgentSubmission) = mock.submitAgent(submission)
    override fun getAssignment(agent: AssignedAgent): IterationAssignment = mock.getAssignment(agent)
    override fun describe(): FederatedIteration = mock.describe()
}

class FederatedIterationBackground(
    val iterationIds: Set<String>,
    worker: Worker,
    val testEnv: TestWorkflowEnvironment,
) : AutoCloseable {
    val mock: FederatedIterationWorkflow = mock()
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
                workflow.execute(FederatedIteration())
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
        
        pending.forEach { it.get() }
    }
}
