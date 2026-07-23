package org.jetbrains.ifed.driver.core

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
import org.jetbrains.ifed.common.types.AssignSeparationPolicy
import org.jetbrains.ifed.common.types.ComputationPolicy
import org.jetbrains.ifed.common.types.Requirements
import org.jetbrains.ifed.driver.api.http.Computation
import org.jetbrains.ifed.driver.api.http.FederatedIterationResult
import org.jetbrains.ifed.driver.api.http.FederatedTask
import org.jetbrains.ifed.driver.api.http.InvalidTaskIdException
import org.jetbrains.ifed.driver.api.temporal.Constants
import org.jetbrains.ifed.driver.api.temporal.FederatedIterationWorkflow
import org.jetbrains.ifed.driver.api.temporal.WorkflowIteration
import org.jetbrains.ifed.engine.api.common.ComputationEngine
import org.jetbrains.ifed.population.Population
import org.jetbrains.ifed.population.VersionRange
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import java.nio.file.Path
import java.time.Duration

class DriverCoreIdempotencyTest {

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

    // Constructs a minimal FederatedTask; taskId drives idempotency.
    private fun makeFederatedTask(taskId: String? = null) = FederatedTask(
        taskId = taskId,
        population = Population(name = "test/pop", cardinality = 0, version = VersionRange.of("0.0.0")),
        computation = Computation(
            engine = ComputationEngine(),
            serverPlan = ArtifactReference("plan.pb", ""),
            agentPlan = ArtifactReference("agent_plan.pb", ""),
            sourceState = ArtifactReference("src", ""),
            policy = ComputationPolicy(emptyList(), AssignSeparationPolicy(0, null, 0), Requirements()),
        ),
        iterationCount = 1,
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

    // Fast-completing iteration so the task finishes within virtual time.
    private fun registerCompletingIteration(worker: Worker) {
        worker.registerWorkflowImplementationFactory(FederatedIterationWorkflow::class.java) {
            object : FederatedIterationWorkflow {
                override fun execute(iteration: WorkflowIteration): FederatedIterationResult =
                    FederatedIterationResult(ArtifactReference(iteration.targetState, ""))
                override fun propose(proposal: AgentProposal) {}
                override fun submit(submission: AgentSubmission) {}
                override fun abort(abort: AgentAbort) {}
                override fun agentTask(): AgentTask = error("not used")
                override fun getApproval(agentId: String): AgentProposalUpload = error("not used")
                override fun getAbortStats(): IterationErrorStats = error("not used")
            }
        }
    }

    @Test
    fun `explicit id reuse while running - second createTask returns same taskId and does not throw`(
        testEnv: TestWorkflowEnvironment,
    ) = runTest {
        startDriverWorker(testEnv, ::registerBlockingIteration)

        val core = makeCore(testEnv)
        val first = core.createTask(makeFederatedTask(taskId = "task-fixed"))
        assertEquals("task-fixed", first.taskId, "first create must honor explicit id")
        assertEquals(false, first.reused, "first create is a real create, not a reuse")

        // Advance virtual time so the workflow is fully running before the second create.
        testEnv.sleep(Duration.ofSeconds(1))

        // Second create with same id: REJECT_DUPLICATE fires → catch → getTaskStatus; must not throw.
        val second = core.createTask(makeFederatedTask(taskId = "task-fixed"))
        assertEquals("task-fixed", second.taskId, "second create must return same taskId")
        assertEquals(true, second.reused, "second create with an existing id must be flagged reused")

        // taskUrl encodes workflowId/runId; equal taskUrls prove both calls hit the same run.
        assertEquals(
            first.taskUrl,
            second.taskUrl,
            "second createTask must reuse the running execution, not start a new one",
        )
        // Confirm second call resolves to the running task: result and error are null.
        assertEquals(null, second.result, "reused running task must not have a result yet")
        assertEquals(null, second.error, "reused running task must not have an error")

        core.close()
    }

    @Test
    fun `null taskId - two creates produce different auto-generated ids`(
        testEnv: TestWorkflowEnvironment,
    ) = runTest {
        startDriverWorker(testEnv, ::registerBlockingIteration)

        val core = makeCore(testEnv)
        val first = core.createTask(makeFederatedTask(taskId = null))
        val second = core.createTask(makeFederatedTask(taskId = null))

        assertNotNull(first.taskId, "auto-generated id must not be null")
        assertNotNull(second.taskId, "auto-generated id must not be null")
        assertNotEquals(first.taskId, second.taskId, "null taskId must produce a fresh id each call")
        assertEquals(false, second.reused, "an auto-generated create is never a reuse")

        core.close()
    }

    @Test
    fun `explicit id reuse after completion - second createTask returns same id no new run`(
        testEnv: TestWorkflowEnvironment,
    ) = runTest {
        startDriverWorker(testEnv, ::registerCompletingIteration)

        val core = makeCore(testEnv)
        val first = core.createTask(makeFederatedTask(taskId = "task-completed"))
        assertEquals("task-completed", first.taskId)

        // Let the fast-completing workflow finish in virtual time.
        testEnv.sleep(Duration.ofSeconds(2))

        val statusAfterCompletion = core.getTaskStatus("task-completed")
        // Capture the runId embedded in taskUrl before the second create.
        val runIdFromTaskUrl = statusAfterCompletion.taskUrl

        // Second create: workflow is COMPLETED → REJECT_DUPLICATE fires → getTaskStatus returns the completed run.
        val second = core.createTask(makeFederatedTask(taskId = "task-completed"))
        assertEquals("task-completed", second.taskId, "reuse must return the same task id")
        assertEquals(true, second.reused, "reuse of a completed task must be flagged reused")

        // taskUrl must still point to the original run (not a new run started).
        assertEquals(
            runIdFromTaskUrl,
            second.taskUrl,
            "second create must reuse the completed run, not start a new one",
        )

        core.close()
    }

    @Test
    fun `path-reserved explicit id is rejected by core before any run`(testEnv: TestWorkflowEnvironment) = runTest {
        // uniform: DriverCore validates the id, so the sim (in-process) path rejects it exactly like the HTTP route
        val core = makeCore(testEnv)
        val thrown = runCatching { core.createTask(makeFederatedTask(taskId = "..")) }.exceptionOrNull()
        assertTrue(thrown is InvalidTaskIdException, "expected InvalidTaskIdException, got: $thrown")
        core.close()
    }
}
