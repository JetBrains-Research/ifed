import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowFailedException
import io.temporal.client.WorkflowStub
import io.temporal.failure.ApplicationFailure
import io.temporal.testing.TestWorkflowEnvironment
import io.temporal.testing.TestWorkflowExtension
import io.temporal.worker.Worker
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.assigner.*
import org.jetbrains.ifed.driver.api.AgentIterationSubmission
import org.jetbrains.ifed.driver.api.AssignedAgent
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.extension.RegisterExtension
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import java.time.Duration
import java.util.concurrent.ExecutionException


class AgentSessionWorkflowTest {
    @RegisterExtension
    val testWorkflowExtension: TestWorkflowExtension = TestWorkflowExtension.newBuilder()
        .registerWorkflowImplementationTypes(AgentSessionWorkflowImpl::class.java)
        .setDoNotStart(true)
        // for debug uncomment:
        // .setWorkerOptions(WorkerOptions.newBuilder().setDefaultDeadlockDetectionTimeout(60000).build())
        // .setUseTimeskipping(false)
        .build()

    @Test
    fun testPassesParameters(workflow: AgentSessionWorkflow, worker: Worker, testEnv: TestWorkflowEnvironment) {
        val context = AgentSessionContext(iterationIds = setOf("iter1"))
        val bg = FederatedIterationBackground(setOf("iter1"), worker, testEnv)
        val iters = bg.use { iters ->
            val fut = WorkflowClient.execute<AgentSessionResult> { workflow.execute(context) }
            workflow.assign(AgentAssignment(setOf("iter1")))
            workflow.submit(
                IterationSubmission(
                    "iter1",
                    ArtifactReference("checkpoint")
                )
            )

            val result = fut.get()
            assertEquals(1, result.submissions.size)
            assertTrue(result.submissions.any { sub -> sub.iterationId == "iter1" })
            iters.mock
        }

        val assignCaptor = argumentCaptor<AssignedAgent>()
        val submitCaptor = argumentCaptor<AgentIterationSubmission>()
        verify(iters, times(1)).assignAgent(assignCaptor.capture())
        verify(iters, times(1)).submitAgent(submitCaptor.capture())
        val agentId = WorkflowStub.fromTyped(workflow).execution.workflowId
        assertEquals(agentId, assignCaptor.allValues[0].agentId)
        submitCaptor.allValues[0].let {
            assertEquals(agentId, it.agentId)
            assertEquals("checkpoint", it.checkpoint.path)
        }
    }

    @Test
    fun testMultipleIterations(workflow: AgentSessionWorkflow, worker: Worker, testEnv: TestWorkflowEnvironment) {
        val context = AgentSessionContext(iterationIds = setOf("it1", "it2"))
        val bg = FederatedIterationBackground(setOf("it1", "it2"), worker, testEnv)
        val iters = bg.use { iters ->
            val fut = WorkflowClient.execute<AgentSessionResult> { workflow.execute(context) }
            workflow.assign(AgentAssignment(setOf("it1", "it2")))
            workflow.submit(IterationSubmission("it1"))
            workflow.submit(IterationSubmission("it2"))

            val result = fut.get()
            assertEquals(2, result.submissions.size)
            assertTrue(result.submissions.any { sub -> sub.iterationId == "it1" })
            assertTrue(result.submissions.any { sub -> sub.iterationId == "it2" })
            iters.mock
        }

        val assignCaptor = argumentCaptor<AssignedAgent>()
        val submitCaptor = argumentCaptor<AgentIterationSubmission>()
        verify(iters, times(2)).assignAgent(assignCaptor.capture())
        verify(iters, times(2)).submitAgent(submitCaptor.capture())
        val agentId = WorkflowStub.fromTyped(workflow).execution.workflowId
        assertEquals(agentId, assignCaptor.allValues[0].agentId)
        assertEquals(agentId, assignCaptor.allValues[1].agentId)
        assertEquals(agentId, submitCaptor.allValues[0].agentId)
        assertEquals(agentId, submitCaptor.allValues[1].agentId)
    }

    @Test
    fun testPartialAssignment(workflow: AgentSessionWorkflow, worker: Worker, testEnv: TestWorkflowEnvironment) {
        val context = AgentSessionContext(iterationIds = setOf("it1", "it2"))
        val bg = FederatedIterationBackground(setOf("it1", "it2"), worker, testEnv)
        val iters = bg.use { iters ->
            val fut = WorkflowClient.execute<AgentSessionResult> { workflow.execute(context) }
            workflow.assign(AgentAssignment(setOf("it1")))
            workflow.submit(IterationSubmission("it1"))

            val result = fut.get()
            assertEquals(1, result.submissions.size)
            assertTrue(result.submissions.any { sub -> sub.iterationId == "it1" })
            assertFalse(result.submissions.any { sub -> sub.iterationId == "it2" })
            iters.mock
        }

        val assignCaptor = argumentCaptor<AssignedAgent>()
        val submitCaptor = argumentCaptor<AgentIterationSubmission>()
        verify(iters, times(1)).assignAgent(assignCaptor.capture())
        verify(iters, times(1)).submitAgent(submitCaptor.capture())
    }

    @Test
    fun testAssignmentTimeout(workflow: AgentSessionWorkflow, worker: Worker, testEnv: TestWorkflowEnvironment) {
        val context = AgentSessionContext(iterationIds = setOf("it1"))

        testEnv.start()
        val exc = assertThrows<WorkflowFailedException> {
            workflow.execute(context)
        }

        assertTrue(exc.cause is ApplicationFailure)
        val appFailure = exc.cause as ApplicationFailure
        assertFalse(appFailure.type.contains("Retryable"))
        assertTrue(appFailure.originalMessage.contains("No assignment received in time"))
    }

    @Test
    fun testSubmissionTimeout(workflow: AgentSessionWorkflow, worker: Worker, testEnv: TestWorkflowEnvironment) {
        val context = AgentSessionContext(
            iterationIds = setOf("it1", "it2"),
            assignToSubmitTimeout = Duration.ofSeconds(0)
        )
        val bg = FederatedIterationBackground(setOf("it1", "it2"), worker, testEnv)
        bg.use {
            val fut = WorkflowClient.execute<AgentSessionResult> { workflow.execute(context) }
            workflow.assign(AgentAssignment(setOf("it1", "it2")))
            workflow.submit(IterationSubmission("it1"))
            // no submit for it2
            val exc = assertThrows<ExecutionException> { fut.get() }
            assertTrue(exc.cause is WorkflowFailedException)
            assertTrue(exc.cause?.cause is ApplicationFailure)
            val appFailure = exc.cause?.cause as ApplicationFailure
            assertFalse(appFailure.type.contains("Retryable"))
            assertTrue(appFailure.originalMessage.contains("No submission received in time"))
        }
    }

    /*
    @Test
    fun `test workflow fails when insufficient submissions received in time`() {
        testWorkflowExtension.testEnvironment.start()

        val iterationIds = setOf("iter1", "iter2", "iter3")
        val context = createContext(iterationIds, assignToSubmitTimeout = Duration.ofSeconds(1))
        val workflow = testWorkflowExtension.workflowClient.newWorkflowStub(
            AgentSessionWorkflow::class.java,
            "agent-test-3"
        )

        testWorkflowExtension.testEnvironment.registerDelayedCallback(Duration.ofMillis(100)) {
            workflow.assign(AgentAssignment(iterationIds))
        }

        testWorkflowExtension.testEnvironment.registerDelayedCallback(Duration.ofMillis(200)) {
            // Only submit 2 out of 3 required submissions
            workflow.submit(IterationSubmission("iter1", createCheckpoint("checkpoint1")))
            workflow.submit(IterationSubmission("iter2", createCheckpoint("checkpoint2")))
        }

        val exception = assertThrows<WorkflowFailedException> {
            workflow.execute(context)
        }

        assertTrue(exception.cause is ApplicationFailure)
        val appFailure = exception.cause as ApplicationFailure
        assertFalse(appFailure.type.contains("Retryable"))
        assertTrue(appFailure.originalMessage.contains("No submission received in time"))
    }

    @Test
    fun `test partial assignment - only assigned iterations are expected`() {
        testWorkflowExtension.testEnvironment.start()

        val eligibleIterations = setOf("iter1", "iter2", "iter3", "iter4")
        val assignedIterations = setOf("iter2", "iter3")
        val context = createContext(eligibleIterations)
        val workflow = testWorkflowExtension.workflowClient.newWorkflowStub(
            AgentSessionWorkflow::class.java,
            "agent-test-4"
        )

        testWorkflowExtension.testEnvironment.registerDelayedCallback(Duration.ofMillis(100)) {
            workflow.assign(AgentAssignment(assignedIterations))
        }

        testWorkflowExtension.testEnvironment.registerDelayedCallback(Duration.ofMillis(200)) {
            workflow.submit(IterationSubmission("iter2", createCheckpoint("checkpoint2")))
            workflow.submit(IterationSubmission("iter3", createCheckpoint("checkpoint3")))
        }

        val result = workflow.execute(context)

        // Should only expect submissions for the intersection (iter2, iter3)
        assertEquals(2, result.submissions.size)
        assertTrue(result.submissions.any { it.iterationId == "iter2" })
        assertTrue(result.submissions.any { it.iterationId == "iter3" })
    }

    @Test
    fun `test submissions for non-assigned iterations are ignored`() {
        testWorkflowExtension.testEnvironment.start()

        val eligibleIterations = setOf("iter1", "iter2")
        val assignedIterations = setOf("iter1", "iter2")
        val context = createContext(eligibleIterations)
        val workflow = testWorkflowExtension.workflowClient.newWorkflowStub(
            AgentSessionWorkflow::class.java,
            "agent-test-5"
        )

        testWorkflowExtension.testEnvironment.registerDelayedCallback(Duration.ofMillis(100)) {
            workflow.assign(AgentAssignment(assignedIterations))
        }

        testWorkflowExtension.testEnvironment.registerDelayedCallback(Duration.ofMillis(200)) {
            // Submit for assigned iterations
            workflow.submit(IterationSubmission("iter1", createCheckpoint("checkpoint1")))
            workflow.submit(IterationSubmission("iter2", createCheckpoint("checkpoint2")))
            // Submit for non-assigned iteration (should be ignored)
            workflow.submit(IterationSubmission("iter999", createCheckpoint("checkpoint999")))
        }

        val result = workflow.execute(context)

        // Should only have 2 submissions, iter999 should be ignored
        assertEquals(2, result.submissions.size)
        assertTrue(result.submissions.any { it.iterationId == "iter1" })
        assertTrue(result.submissions.any { it.iterationId == "iter2" })
        assertFalse(result.submissions.any { it.iterationId == "iter999" })
    }

    @Test
    fun `test no effective assignment when no intersection between eligible and assigned`() {
        testWorkflowExtension.testEnvironment.start()

        val eligibleIterations = setOf("iter1", "iter2")
        val assignedIterations = setOf("iter3", "iter4")
        val context = createContext(eligibleIterations)
        val workflow = testWorkflowExtension.workflowClient.newWorkflowStub(
            AgentSessionWorkflow::class.java,
            "agent-test-6"
        )

        testWorkflowExtension.testEnvironment.registerDelayedCallback(Duration.ofMillis(100)) {
            workflow.assign(AgentAssignment(assignedIterations))
        }

        // No submissions needed as effective set is empty
        val result = workflow.execute(context)

        // Should have 0 submissions as there's no intersection
        assertEquals(0, result.submissions.size)
    }

    @Test
    fun `test workflow with single iteration`() {
        testWorkflowExtension.testEnvironment.start()

        val iterationIds = setOf("iter1")
        val context = createContext(iterationIds)
        val workflow = testWorkflowExtension.workflowClient.newWorkflowStub(
            AgentSessionWorkflow::class.java,
            "agent-test-7"
        )

        testWorkflowExtension.testEnvironment.registerDelayedCallback(Duration.ofMillis(100)) {
            workflow.assign(AgentAssignment(iterationIds))
        }

        testWorkflowExtension.testEnvironment.registerDelayedCallback(Duration.ofMillis(200)) {
            workflow.submit(IterationSubmission("iter1", createCheckpoint("checkpoint1")))
        }

        val result = workflow.execute(context)

        assertEquals(1, result.submissions.size)
        assertEquals("iter1", result.submissions[0].iterationId)
    }

    private fun createContext(
        iterationIds: Set<String>,
        evalToAssignTimeout: Duration = Duration.ofSeconds(10),
        assignToSubmitTimeout: Duration = Duration.ofSeconds(10)
    ) = AgentSessionContext(
        populationName = "test-population",
        iterationIds = iterationIds,
        evalToAssignTimeout = evalToAssignTimeout,
        assignToSubmitTimeout = assignToSubmitTimeout
    )

    private fun createCheckpoint(value: String) = ArtifactReference(
        storageId = "test-storage",
        key = value
    )*/
}
