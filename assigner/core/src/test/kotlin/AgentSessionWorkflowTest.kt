import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowFailedException
import io.temporal.client.WorkflowStub
import io.temporal.failure.ApplicationFailure
import io.temporal.testing.TestWorkflowEnvironment
import io.temporal.testing.TestWorkflowExtension
import io.temporal.worker.Worker
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.assigner.api.*
import org.jetbrains.ifed.assigner.core.AgentSessionWorkflowImpl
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
        val context = AgentSessionContext(eligibleIterationIds = setOf("iter1"))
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
        val context = AgentSessionContext(eligibleIterationIds = setOf("it1", "it2"))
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
        val context = AgentSessionContext(eligibleIterationIds = setOf("it1", "it2"))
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
    fun testAssignmentTimeout(workflow: AgentSessionWorkflow, testEnv: TestWorkflowEnvironment) {
        val context = AgentSessionContext(eligibleIterationIds = setOf("it1"))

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
            eligibleIterationIds = setOf("it1", "it2"),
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

    @Test
    fun testIgnoreUnknownSubmissions(workflow: AgentSessionWorkflow, worker: Worker, testEnv: TestWorkflowEnvironment) {
        val context = AgentSessionContext(eligibleIterationIds = setOf("it1"))
        val bg = FederatedIterationBackground(setOf("it1"), worker, testEnv)
        bg.use {
            val fut = WorkflowClient.execute<AgentSessionResult> { workflow.execute(context) }
            workflow.assign(AgentAssignment(setOf("it1", "it9999")))
            workflow.submit(IterationSubmission("it1"))
            workflow.submit(IterationSubmission("it9999"))
            val result = fut.get()
            assertEquals(1, result.submissions.size)
            assertTrue(result.submissions.any { sub -> sub.iterationId == "it1" })
            assertFalse(result.submissions.any { sub -> sub.iterationId == "it999" })
        }
    }

    @Test
    fun testNoEffectiveAssignment(workflow: AgentSessionWorkflow, testEnv: TestWorkflowEnvironment) {
        val context = AgentSessionContext(eligibleIterationIds = setOf("it1"))
        testEnv.start()
        val fut = WorkflowClient.execute<AgentSessionResult> { workflow.execute(context) }
        workflow.assign(AgentAssignment(setOf("it9999")))
        val exc = assertThrows<ExecutionException> { fut.get() }
        assertTrue(exc.cause is WorkflowFailedException)
        assertTrue(exc.cause?.cause is ApplicationFailure)
        val appFailure = exc.cause?.cause as ApplicationFailure
        assertFalse(appFailure.type.contains("Retryable"))
        assertTrue(appFailure.originalMessage.contains("No iterations assigned to agent"))
    }
}
