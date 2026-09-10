package org.jetbrains.ifed.assigner.core

import io.mockk.mockk
import io.temporal.api.enums.v1.WorkflowExecutionStatus
import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowOptions
import io.temporal.client.WorkflowStub
import io.temporal.testing.TestWorkflowEnvironment
import io.temporal.workflow.Workflow
import io.temporal.workflow.WorkflowInterface
import io.temporal.workflow.WorkflowMethod
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.assigner.api.http.AgentProposal
import org.jetbrains.ifed.assigner.api.http.AgentSubmission
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

// --- minimal dummy workflow types ------------------------------------------
// These are top-level so Temporal's reflection-based instantiation works.
// The registered type does not need to be FederatedIterationWorkflow — describe()
// on any workflow ID is agnostic to the registered type.

@WorkflowInterface
interface ProposeRejectionBlockingWorkflow {
    @WorkflowMethod
    fun run()
}

class ProposeRejectionBlockingWorkflowImpl : ProposeRejectionBlockingWorkflow {
    // blocks until cancelled; simulates a long-running federate phase
    override fun run() = Workflow.await { false }
}

@WorkflowInterface
interface ProposeRejectionCompletingWorkflow {
    @WorkflowMethod
    fun run()
}

class ProposeRejectionCompletingWorkflowImpl : ProposeRejectionCompletingWorkflow {
    // returns immediately; simulates an iteration that has finished
    override fun run() {}
}

/**
 * Unit coverage for the three new soft-decline paths in AssignerCore.propose
 * added to fix the "cancelled iteration with ASSIGNABLE=true surfaces as HTTP 500" bug.
 *
 * Uses TestWorkflowEnvironment (in-memory Temporal server, no Docker) so that
 * WorkflowStub.fromTyped(...).describe() returns real workflow statuses.
 */
@Timeout(60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ProposeRejectionTest {

    companion object {
        private const val TASK_QUEUE = "propose-rejection-test-q"
        // each tick advances simulated time by 1 s; 30 ticks = 30 s max wait
        private const val POLL_TICKS = 30
    }

    // --- fixture ---------------------------------------------------------------

    private lateinit var testEnv: TestWorkflowEnvironment
    private lateinit var core: AssignerCore

    @BeforeEach
    fun setUp() {
        testEnv = TestWorkflowEnvironment.newInstance()
        val worker = testEnv.newWorker(TASK_QUEUE)
        worker.registerWorkflowImplementationTypes(ProposeRejectionBlockingWorkflowImpl::class.java)
        worker.registerWorkflowImplementationTypes(ProposeRejectionCompletingWorkflowImpl::class.java)
        testEnv.start()

        core = AssignerCore(
            ctx = AssignerCoreContext(
                longPollTimeout = Duration.ofSeconds(5),
                pollerInterval = Duration.ofSeconds(5),
                contributionSizeLimitMb = 100,
                accessTtl = Duration.ofMinutes(10),
            ),
            client = testEnv.workflowClient,
            dependencies = mockk(relaxed = true),
        )
    }

    @AfterEach
    fun tearDown() {
        core.close()
        testEnv.close()
    }

    // --- helpers ---------------------------------------------------------------

    private fun options(workflowId: String) =
        WorkflowOptions.newBuilder()
            .setTaskQueue(TASK_QUEUE)
            .setWorkflowId(workflowId)
            .build()

    /** Advances simulated time until the workflow reaches the expected status. */
    private fun awaitStatus(stub: WorkflowStub, expected: WorkflowExecutionStatus) {
        repeat(POLL_TICKS) {
            val actual = stub.describe().workflowExecutionInfo.status
            if (actual == expected) return
            testEnv.sleep(Duration.ofSeconds(1))
        }
    }

    // --- tests -----------------------------------------------------------------

    /**
     * Headline bug: iteration workflow was RUNNING with ASSIGNABLE=true, then was
     * CANCELLED (driver only clears ASSIGNABLE on the success path). An agent that
     * finished computing then proposes — propose must soft-decline, not throw.
     *
     * Constructed by starting a blocking workflow, cancelling it, then proposing.
     * ASSIGNABLE is not set on the dummy workflow because the status check fires
     * before the assignable guard; any CANCELLED workflow triggers this path.
     */
    @Test
    fun `propose against cancelled iteration returns soft decline without throwing`() = runTest {
        val wfId = "test-cancelled-iteration"
        val typed = testEnv.workflowClient.newWorkflowStub(
            ProposeRejectionBlockingWorkflow::class.java, options(wfId)
        )
        WorkflowClient.execute { typed.run() }
        // let the workflow reach its blocking Workflow.await
        testEnv.sleep(Duration.ofSeconds(1))

        val untyped = WorkflowStub.fromTyped(typed)
        untyped.cancel()
        awaitStatus(untyped, WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_CANCELED)

        val decision = core.propose(AgentProposal(agentId = "agent-1", iterationId = wfId, sizeMb = 1))

        assertNull(decision.upload, "cancelled iteration must produce soft decline — upload must be null")
        assertEquals("agent-1", decision.agentId)
        assertEquals(wfId, decision.iterationId)
    }

    /**
     * An iterationId that has never been started: describe() throws, the catch in
     * propose returns a soft decline rather than propagating the exception.
     */
    @Test
    fun `propose against non-existent iterationId returns soft decline without throwing`() = runTest {
        val decision = core.propose(
            AgentProposal(agentId = "agent-2", iterationId = "never-started-workflow", sizeMb = 1)
        )

        assertNull(decision.upload, "non-existent workflow must produce soft decline — upload must be null")
        assertEquals("agent-2", decision.agentId)
        assertEquals("never-started-workflow", decision.iterationId)
    }

    /**
     * A completed iteration — ASSIGNABLE may have been left set in a race between the
     * driver clearing it and the workflow closing; status == COMPLETED prevents propose
     * from signalling the closed workflow.
     */
    @Test
    fun `propose against completed iteration returns soft decline without throwing`() = runTest {
        val wfId = "test-completed-iteration"
        val typed = testEnv.workflowClient.newWorkflowStub(
            ProposeRejectionCompletingWorkflow::class.java, options(wfId)
        )
        WorkflowClient.execute { typed.run() }
        awaitStatus(
            WorkflowStub.fromTyped(typed),
            WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_COMPLETED,
        )

        val decision = core.propose(AgentProposal(agentId = "agent-3", iterationId = wfId, sizeMb = 1))

        assertNull(decision.upload, "completed iteration must produce soft decline — upload must be null")
        assertEquals("agent-3", decision.agentId)
        assertEquals(wfId, decision.iterationId)
    }

    /**
     * Regression guard: the size-limit rejection fires before any workflow lookup.
     * Proved by using a non-existent workflow ID that would surface a throw if
     * describe() were ever reached for an oversized proposal.
     */
    @Test
    fun `propose exceeding size limit declines before any workflow lookup`() = runTest {
        // 999 MB > the 100 MB limit; "any-nonexistent-id" would throw on describe()
        val decision = core.propose(
            AgentProposal(agentId = "agent-4", iterationId = "any-nonexistent-id", sizeMb = 999)
        )

        assertNull(decision.upload, "oversized proposal must produce soft decline — upload must be null")
        assertEquals("agent-4", decision.agentId)
    }

    /**
     * The driver builds the upload path out of the agent id, so an id that is not a plain
     * path segment is declined here, before the iteration is signalled at all.
     */
    @Test
    fun `propose with a path-traversal agent id declines before any workflow lookup`() = runTest {
        val decision = core.propose(
            AgentProposal(agentId = "../../other-task/result", iterationId = "any-nonexistent-id", sizeMb = 1)
        )

        assertNull(decision.upload, "traversal agent id must produce soft decline — upload must be null")
    }

    @Test
    fun `submit with a path-traversal agent id is refused before any workflow lookup`() = runTest {
        assertFalse(
            core.submit(
                AgentSubmission(
                    agentId = "../../other-task/result",
                    iterationId = "any-nonexistent-id",
                    checksum = "c1",
                )
            )
        )
    }
}
