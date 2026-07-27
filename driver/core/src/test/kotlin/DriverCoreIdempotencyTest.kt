package org.jetbrains.ifed.driver.core

import io.temporal.api.common.v1.WorkflowExecution
import io.temporal.api.enums.v1.WorkflowExecutionStatus
import io.temporal.api.workflowservice.v1.DescribeWorkflowExecutionRequest
import io.temporal.client.WorkflowNotFoundException
import io.temporal.testing.TestWorkflowEnvironment
import io.temporal.testing.TestWorkflowExtension
import io.temporal.worker.Worker
import io.temporal.workflow.Workflow
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.assigner.api.http.AgentAbort
import org.jetbrains.ifed.assigner.api.http.AgentProposal
import org.jetbrains.ifed.assigner.api.http.AgentProposalUpload
import org.jetbrains.ifed.assigner.api.http.AgentSubmission
import org.jetbrains.ifed.assigner.api.http.AgentTask
import org.jetbrains.ifed.assigner.api.http.IterationErrorStats
import org.jetbrains.ifed.driver.api.http.DEFAULT_PRINCIPAL
import org.jetbrains.ifed.driver.api.http.FederatedIterationResult
import org.jetbrains.ifed.driver.api.temporal.Constants
import org.jetbrains.ifed.driver.api.temporal.FederatedIterationWorkflow
import org.jetbrains.ifed.driver.api.temporal.WorkflowIteration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import java.nio.file.Path
import java.time.Duration

// Task ids are server-assigned (the Temporal workflow id); tenancy is the owner memo, checked on every access.
class DriverCoreIdempotencyTest {

    // The principal is the caller's email.
    private val principalA = "alice@example.com"
    private val principalB = "bob@example.com"

    @RegisterExtension
    val testWorkflowExtension: TestWorkflowExtension = TestWorkflowExtension.newBuilder()
        .registerWorkflowImplementationTypes(FederatedTaskWorkflowImpl::class.java)
        .setDoNotStart(true)
        .build()

    // DriverCore.startTask starts on DRIVER_TASK_QUEUE, so parent + child must run on a worker for that queue.
    private fun startDriverWorker(testEnv: TestWorkflowEnvironment, registerIteration: (Worker) -> Unit) {
        val worker = testEnv.newWorker(Constants.DRIVER_TASK_QUEUE)
        worker.registerWorkflowImplementationTypes(FederatedTaskWorkflowImpl::class.java)
        registerIteration(worker)
        testEnv.start()
    }

    // temporalUiUrl is set so that taskUrl in FederatedTaskStatus encodes the runId.
    private fun makeCore(testEnv: TestWorkflowEnvironment): DriverCore =
        DriverCore(
            testEnv.workflowClient,
            ArtifactStorageSpec.Fs(rootDir = Path.of("/tmp")),
            temporalUiUrl = "http://temporal-ui",
            workDir = "",
        )

    // Blocks in virtual time so the parent FederatedTaskWorkflow stays RUNNING during the test.
    private fun registerBlockingIteration(worker: Worker) {
        worker.registerWorkflowImplementationFactory(FederatedIterationWorkflow::class.java) {
            object : FederatedIterationWorkflow {
                override fun execute(iteration: WorkflowIteration): FederatedIterationResult {
                    Workflow.sleep(Duration.ofMinutes(60))
                    return FederatedIterationResult(ArtifactReference(iteration.targetState, ""))
                }
                override fun propose(proposal: AgentProposal) {}
                override fun submit(submission: AgentSubmission) {}
                override fun abort(abort: AgentAbort) {}
                override fun agentTask(): AgentTask = error("not used")
                override fun getApproval(agentId: String): AgentProposalUpload = error("not used")
                override fun getAbortStats(): IterationErrorStats = error("not used")
            }
        }
    }

    private fun workflowStatus(testEnv: TestWorkflowEnvironment, taskId: String): WorkflowExecutionStatus =
        testEnv.workflowServiceStubs.blockingStub().describeWorkflowExecution(
            DescribeWorkflowExecutionRequest.newBuilder()
                .setNamespace(testEnv.workflowClient.options.namespace)
                .setExecution(WorkflowExecution.newBuilder().setWorkflowId(taskId).build())
                .build()
        ).workflowExecutionInfo.status

    @Test
    fun `create returns a server-assigned id that the owner can read back`(
        testEnv: TestWorkflowEnvironment,
    ) = runTest {
        startDriverWorker(testEnv, ::registerBlockingIteration)

        val core = makeCore(testEnv)
        val created = core.createTask(federatedTask(principalA), principalA)
        assertTrue(created.taskId.isNotBlank(), "create must return a server-assigned id")

        testEnv.sleep(Duration.ofSeconds(1))

        val status = core.getTaskStatus(created.taskId, principalA)
        assertEquals(created.taskId, status.taskId, "getTaskStatus must round-trip the same id")
        assertEquals(created.taskUrl, status.taskUrl, "status must resolve the same run")

        core.close()
    }

    @Test
    fun `two creates produce two distinct server-assigned ids`(
        testEnv: TestWorkflowEnvironment,
    ) = runTest {
        startDriverWorker(testEnv, ::registerBlockingIteration)

        val core = makeCore(testEnv)
        val first = core.createTask(federatedTask(principalA), principalA)
        val second = core.createTask(federatedTask(principalA), principalA)

        assertTrue(first.taskId.isNotBlank())
        assertTrue(second.taskId.isNotBlank())
        assertNotEquals(first.taskId, second.taskId, "every create must start a fresh workflow")
        assertNotEquals(first.taskUrl, second.taskUrl, "distinct ids must map to distinct runs")

        core.close()
    }

    @Test
    fun `DEFAULT_PRINCIPAL round-trip - create and get with local scope`(
        testEnv: TestWorkflowEnvironment,
    ) = runTest {
        startDriverWorker(testEnv, ::registerBlockingIteration)

        val core = makeCore(testEnv)
        val created = core.createTask(federatedTask(DEFAULT_PRINCIPAL), DEFAULT_PRINCIPAL)

        testEnv.sleep(Duration.ofSeconds(1))

        val status = core.getTaskStatus(created.taskId, DEFAULT_PRINCIPAL)
        assertEquals(created.taskId, status.taskId)

        core.close()
    }

    @Test
    fun `isolation - a non-owner reading another principal's task gets 404`(
        testEnv: TestWorkflowEnvironment,
    ) = runTest {
        startDriverWorker(testEnv, ::registerBlockingIteration)

        val core = makeCore(testEnv)
        val created = core.createTask(federatedTask(principalA), principalA)

        testEnv.sleep(Duration.ofSeconds(1))

        val ex = runCatching { core.getTaskStatus(created.taskId, principalB) }.exceptionOrNull()
        assertTrue(ex is WorkflowNotFoundException, "expected WorkflowNotFoundException, got: $ex")

        core.close()
    }

    @Test
    fun `isolation - a non-owner aborting another principal's task gets 404 and the task keeps running`(
        testEnv: TestWorkflowEnvironment,
    ) = runTest {
        startDriverWorker(testEnv, ::registerBlockingIteration)

        val core = makeCore(testEnv)
        val created = core.createTask(federatedTask(principalA), principalA)

        testEnv.sleep(Duration.ofSeconds(1))

        val ex = runCatching { core.abortTask(created.taskId, force = true, principalB) }.exceptionOrNull()
        assertTrue(ex is WorkflowNotFoundException, "a foreign abort must 404, not report cancelled: $ex")

        assertEquals(
            WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_RUNNING,
            workflowStatus(testEnv, created.taskId),
            "a refused abort must leave the task running, not report it as cancelled",
        )
        assertEquals(false, core.getTaskStatus(created.taskId, principalA).cancelled)

        core.close()
    }
}
