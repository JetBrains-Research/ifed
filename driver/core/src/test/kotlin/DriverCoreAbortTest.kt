package org.jetbrains.ifed.driver.core

import io.temporal.api.common.v1.WorkflowExecution
import io.temporal.api.enums.v1.WorkflowExecutionStatus
import io.temporal.api.workflowservice.v1.DescribeWorkflowExecutionRequest
import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowNotFoundException
import io.temporal.client.WorkflowOptions
import io.temporal.testing.TestWorkflowEnvironment
import io.temporal.testing.TestWorkflowExtension
import io.temporal.worker.Worker
import io.temporal.workflow.Workflow
import io.temporal.workflow.WorkflowInterface
import io.temporal.workflow.WorkflowMethod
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
import org.jetbrains.ifed.driver.api.http.FederatedTaskStatus
import org.jetbrains.ifed.driver.api.http.isFinished
import org.jetbrains.ifed.driver.api.temporal.Constants
import org.jetbrains.ifed.driver.api.temporal.FederatedIterationWorkflow
import org.jetbrains.ifed.driver.api.temporal.WorkflowIteration
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import java.nio.file.Path
import java.time.Duration

class DriverCoreAbortTest {

    @RegisterExtension
    val testWorkflowExtension: TestWorkflowExtension = TestWorkflowExtension.newBuilder()
        .registerWorkflowImplementationTypes(FederatedTaskWorkflowImpl::class.java)
        .setDoNotStart(true)
        .build()

    private fun makeCore(testEnv: TestWorkflowEnvironment): DriverCore =
        DriverCore(
            testEnv.workflowClient,
            ArtifactStorageSpec.Fs(rootDir = Path.of("/tmp")),
            workDir = "",
        )

    // Mirrors DriverCoreIdempotencyTest: starts a worker on DRIVER_TASK_QUEUE so core.createTask can dispatch.
    private fun startDriverWorker(testEnv: TestWorkflowEnvironment, registerIteration: (Worker) -> Unit) {
        val worker = testEnv.newWorker(Constants.DRIVER_TASK_QUEUE)
        worker.registerWorkflowImplementationTypes(FederatedTaskWorkflowImpl::class.java)
        registerIteration(worker)
        testEnv.start()
    }

    // DriverCore is principal-scoped only; these tests act as the local ("local") caller throughout.
    private suspend fun DriverCore.createLocalTask(): FederatedTaskStatus =
        createTask(federatedTask(DEFAULT_PRINCIPAL), DEFAULT_PRINCIPAL)

    private suspend fun DriverCore.localStatus(taskId: String): FederatedTaskStatus =
        getTaskStatus(taskId, DEFAULT_PRINCIPAL)

    private suspend fun DriverCore.localAbort(taskId: String, force: Boolean): FederatedTaskStatus =
        abortTask(taskId, force, DEFAULT_PRINCIPAL)

    // Registers a child iteration that sleeps so the parent stays RUNNING when we call abort.
    private fun registerSleepingIteration(worker: Worker) {
        worker.registerWorkflowImplementationFactory(FederatedIterationWorkflow::class.java) {
            object : FederatedIterationWorkflow {
                override fun execute(iteration: WorkflowIteration): FederatedIterationResult {
                    io.temporal.workflow.Workflow.sleep(Duration.ofMinutes(60))
                    return FederatedIterationResult(ArtifactReference(iteration.targetState, ""))
                }
                override fun propose(proposal: AgentProposal) {}
                override fun submit(submission: AgentSubmission) {}
                override fun abort(abort: AgentAbort) {}
                override fun agentTask(): AgentTask = error("not used in abort tests")
                override fun getApproval(agentId: String): AgentProposalUpload = error("not used in abort tests")
                override fun getAbortStats(): IterationErrorStats = error("not used in abort tests")
            }
        }
    }

    // Registers a non-task workflow that sleeps, so abortTask sees a live wrong-type workflow.
    private fun registerDummyWorkflow(worker: Worker) {
        worker.registerWorkflowImplementationFactory(DummyWorkflow::class.java) {
            object : DummyWorkflow {
                override fun run() {
                    Workflow.sleep(Duration.ofMinutes(60))
                }
            }
        }
    }

    // cancel() is async: poll status (advancing the test env clock) until cancelled, mirroring the CLI.
    private suspend fun pollUntilCancelled(
        core: DriverCore,
        testEnv: TestWorkflowEnvironment,
        taskId: String,
    ): FederatedTaskStatus {
        repeat(30) {
            val status = core.localStatus(taskId)
            if (status.cancelled) return status
            testEnv.sleep(Duration.ofSeconds(1))
        }
        val status = core.localStatus(taskId)
        assertTrue(status.cancelled, "task $taskId did not reach cancelled within the poll bound")
        return status
    }

    @Test
    fun `abortTask with force=false cancels a running task`(
        testEnv: TestWorkflowEnvironment,
        worker: Worker,
    ) = runTest {
        startDriverWorker(testEnv, ::registerSleepingIteration)

        val core = makeCore(testEnv)
        val created = core.createLocalTask()
        val taskId = created.taskId
        testEnv.sleep(Duration.ofSeconds(1))

        core.localAbort(taskId, force = false)
        val status = pollUntilCancelled(core, testEnv, taskId)

        assertTrue(status.cancelled, "cancelled must be true after graceful cancel")
        assertNull(status.result, "result must be null for a cancelled task")
        assertNull(status.error, "error must be null for a cancelled task")
        assertTrue(status.isFinished(), "isFinished() must return true when cancelled=true")
        core.close()
    }

    @Test
    fun `abortTask with force=true terminates a running task`(
        testEnv: TestWorkflowEnvironment,
        worker: Worker,
    ) = runTest {
        startDriverWorker(testEnv, ::registerSleepingIteration)

        val core = makeCore(testEnv)
        val created = core.createLocalTask()
        val taskId = created.taskId
        testEnv.sleep(Duration.ofSeconds(1))

        val status = core.localAbort(taskId, force = true)

        assertTrue(status.cancelled, "cancelled must be true after force terminate")
        assertNull(status.result, "result must be null for a terminated task")
        assertNull(status.error, "error must be null for a terminated task")
        core.close()
    }

    // An absent task must 404, never claim it was cancelled (a lie about work that may still be running).
    @Test
    fun `abortTask force=false on nonexistent workflow reports not found`(
        testEnv: TestWorkflowEnvironment,
        worker: Worker,
    ) = runTest {
        testEnv.start()
        val core = makeCore(testEnv)

        val result = runCatching { core.localAbort("workflow-that-never-existed", force = false) }
        assertTrue(
            result.exceptionOrNull() is WorkflowNotFoundException,
            "expected WorkflowNotFoundException, got: ${result.exceptionOrNull()}",
        )
        core.close()
    }

    @Test
    fun `abortTask force=true on nonexistent workflow reports not found`(
        testEnv: TestWorkflowEnvironment,
        worker: Worker,
    ) = runTest {
        testEnv.start()
        val core = makeCore(testEnv)

        val result = runCatching { core.localAbort("workflow-that-never-existed", force = true) }
        assertTrue(
            result.exceptionOrNull() is WorkflowNotFoundException,
            "expected WorkflowNotFoundException, got: ${result.exceptionOrNull()}",
        )
        core.close()
    }

    // Pins the exception type the DriverCore catch and the route's 404 mapping both key off.
    @Test
    fun `getTaskStatus on nonexistent workflow throws WorkflowNotFoundException`(
        testEnv: TestWorkflowEnvironment,
        worker: Worker,
    ) = runTest {
        testEnv.start()
        val core = makeCore(testEnv)

        val result = runCatching { core.localStatus("workflow-that-never-existed") }
        assertTrue(result.exceptionOrNull() is WorkflowNotFoundException,
            "Expected WorkflowNotFoundException but got: ${result.exceptionOrNull()}")
        core.close()
    }

    @Test
    fun `abortTask on already-cancelled workflow does not throw (double-abort idempotent)`(
        testEnv: TestWorkflowEnvironment,
        worker: Worker,
    ) = runTest {
        startDriverWorker(testEnv, ::registerSleepingIteration)

        val core = makeCore(testEnv)
        val created = core.createLocalTask()
        val taskId = created.taskId
        testEnv.sleep(Duration.ofSeconds(1))

        core.localAbort(taskId, force = false)
        val first = pollUntilCancelled(core, testEnv, taskId)
        assertTrue(first.cancelled, "first abort must cancel the task")

        // Second call on a closed workflow must not propagate WorkflowNotFoundException.
        core.localAbort(taskId, force = false)
        core.close()
    }

    @Test
    fun `getTaskStatus returns cancelled=false and isFinished=false for a running task`(
        testEnv: TestWorkflowEnvironment,
        worker: Worker,
    ) = runTest {
        startDriverWorker(testEnv, ::registerSleepingIteration)

        val core = makeCore(testEnv)
        val created = core.createLocalTask()
        val taskId = created.taskId
        testEnv.sleep(Duration.ofSeconds(1))

        val status = core.localStatus(taskId)

        assertFalse(status.cancelled, "running task must report cancelled=false")
        assertNull(status.result)
        assertFalse(status.isFinished(), "running task must not be finished")
        core.close()
    }

    @Test
    fun `abortTask on a non-task workflow reports not found without terminating it`(
        testEnv: TestWorkflowEnvironment,
        worker: Worker,
    ) = runTest {
        registerDummyWorkflow(worker)
        testEnv.start()

        val options = WorkflowOptions.newBuilder()
            .setTaskQueue(worker.taskQueue)
            .build()
        val dummy = testEnv.workflowClient.newWorkflowStub(DummyWorkflow::class.java, options)
        WorkflowClient.start { dummy.run() }
        val dummyId = io.temporal.client.WorkflowStub.fromTyped(dummy).execution!!.workflowId
        testEnv.sleep(Duration.ofSeconds(1))

        val core = makeCore(testEnv)

        // Wrong-type id must be indistinguishable from an absent one: 404, and never "cancelled".
        val thrown = runCatching { core.localAbort(dummyId, force = false) }.exceptionOrNull()
        assertTrue(thrown is WorkflowNotFoundException, "expected WorkflowNotFoundException, got: $thrown")

        val describe = testEnv.workflowServiceStubs.blockingStub().describeWorkflowExecution(
            DescribeWorkflowExecutionRequest.newBuilder()
                .setNamespace(testEnv.workflowClient.options.namespace)
                .setExecution(WorkflowExecution.newBuilder().setWorkflowId(dummyId).build())
                .build()
        )
        assertTrue(
            describe.workflowExecutionInfo.status ==
                WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_RUNNING,
            "the dummy workflow must still be RUNNING (the type guard refused the abort)",
        )
        core.close()
    }

    // Pure unit assertions on FederatedTaskStatus — no Temporal required.

    @Test
    fun `isFinished returns true when cancelled=true`() {
        val status = FederatedTaskStatus(taskId = "t", result = null, error = null, cancelled = true)
        assertTrue(status.isFinished())
    }

    @Test
    fun `isFinished returns false when result null and error null and not cancelled`() {
        val status = FederatedTaskStatus(taskId = "t", result = null, error = null, cancelled = false)
        assertFalse(status.isFinished())
    }

    @Test
    fun `cancelled defaults to false in FederatedTaskStatus`() {
        // wire-compat: older drivers omitting the field must deserialize as false
        val status = FederatedTaskStatus(taskId = "t", result = null, error = null)
        assertFalse(status.cancelled)
    }
}

// A trivial non-task workflow used to prove abortTask never terminates a wrong-type id.
@WorkflowInterface
interface DummyWorkflow {
    @WorkflowMethod
    fun run()
}
