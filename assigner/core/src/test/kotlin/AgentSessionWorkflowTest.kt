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
import org.jetbrains.ifed.driver.api.AgentSubmission
import org.jetbrains.ifed.driver.api.AssignedAgent
import org.jetbrains.ifed.driver.api.Computation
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
        val context = AgentSessionContext(
            eligibleTasks = listOf(
                AgentTask(
                    taskId = "t1",
                    iterationId = "iter1",
                    computation = Computation(
                        targetCheckpoint = ArtifactReference(path = "checkpoints/result.ckpt")
                    )
                )
            )
        )
        val bg = FederatedIterationBackground(setOf("iter1"), worker, testEnv)
        val iters = bg.use { iters ->
            val fut = WorkflowClient.execute<AgentSessionResult> { workflow.execute(context) }
            workflow.assign(AgentAssignment(listOf("t1")))
            workflow.submit(TaskSubmission("t1", ArtifactReference("work/checkpoints/result.ckpt")))

            val result = fut.get()
            assertEquals(1, result.submissions.size)
            assertTrue(result.submissions.any { sub -> sub.taskId == "t1" })
            iters.mock
        }

        val assignCaptor = argumentCaptor<AssignedAgent>()
        val submitCaptor = argumentCaptor<AgentSubmission>()
        verify(iters, times(1)).assignAgent(assignCaptor.capture())
        verify(iters, times(1)).submitAgent(submitCaptor.capture())
        val agentId = WorkflowStub.fromTyped(workflow).execution.workflowId
        assertEquals(agentId, assignCaptor.allValues[0].agentId)
        submitCaptor.allValues[0].let {
            assertEquals(agentId, it.agentId)
            assertEquals("work/checkpoints/result.ckpt", it.checkpoint.path)
        }
    }

    @Test
    fun testMultipleIterations(workflow: AgentSessionWorkflow, worker: Worker, testEnv: TestWorkflowEnvironment) {
        val tasks = listOf(
            AgentTask(taskId = "t1", iterationId = "it1"),
            AgentTask(taskId = "t2", iterationId = "it2")
        )
        val context = AgentSessionContext(tasks)
        val bg = FederatedIterationBackground(setOf("it1", "it2"), worker, testEnv)
        val iters = bg.use { iters ->
            val fut = WorkflowClient.execute<AgentSessionResult> { workflow.execute(context) }
            workflow.assign(AgentAssignment(listOf("t1", "t2")))
            workflow.submit(TaskSubmission("t1"))
            workflow.submit(TaskSubmission("t2"))

            val result = fut.get()
            assertEquals(2, result.submissions.size)
            assertTrue(result.submissions.any { sub -> sub.taskId == "t1" })
            assertTrue(result.submissions.any { sub -> sub.taskId == "t2" })
            iters.mock
        }

        val assignCaptor = argumentCaptor<AssignedAgent>()
        val submitCaptor = argumentCaptor<AgentSubmission>()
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
        val tasks = listOf(
            AgentTask(taskId = "t1", iterationId = "it1"),
            AgentTask(taskId = "t2", iterationId = "it2")
        )
        val context = AgentSessionContext(tasks)
        val bg = FederatedIterationBackground(setOf("it1", "it2"), worker, testEnv)
        val iters = bg.use { iters ->
            val fut = WorkflowClient.execute<AgentSessionResult> { workflow.execute(context) }
            workflow.assign(AgentAssignment(listOf("t1")))
            workflow.submit(TaskSubmission("t1"))

            val result = fut.get()
            assertEquals(1, result.submissions.size)
            assertTrue(result.submissions.any { sub -> sub.taskId == "t1" })
            assertFalse(result.submissions.any { sub -> sub.taskId == "t2" })
            iters.mock
        }

        val assignCaptor = argumentCaptor<AssignedAgent>()
        val submitCaptor = argumentCaptor<AgentSubmission>()
        verify(iters, times(1)).assignAgent(assignCaptor.capture())
        verify(iters, times(1)).submitAgent(submitCaptor.capture())
    }

    @Test
    fun testAssignmentTimeout(workflow: AgentSessionWorkflow, testEnv: TestWorkflowEnvironment) {
        val tasks = listOf(AgentTask(taskId = "t1", iterationId = "it1"))
        val context = AgentSessionContext(tasks)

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
        val tasks = listOf(
            AgentTask(taskId = "t1", iterationId = "it1"),
            AgentTask(taskId = "t2", iterationId = "it2")
        )

        val context = AgentSessionContext(
            eligibleTasks = tasks,
            assignToSubmitTimeout = Duration.ofSeconds(1)
        )
        val bg = FederatedIterationBackground(setOf("it1", "it2"), worker, testEnv)
        bg.use {
            val fut = WorkflowClient.execute<AgentSessionResult> { workflow.execute(context) }
            workflow.assign(AgentAssignment(listOf("t1", "t2")))
            workflow.submit(TaskSubmission("t1"))
            // no submit for t2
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
        val tasks = listOf(
            AgentTask(taskId = "t1", iterationId = "it1"),
            AgentTask(taskId = "t2", iterationId = "it2")
        )
        val context = AgentSessionContext(eligibleTasks = tasks)
        val bg = FederatedIterationBackground(setOf("it1"), worker, testEnv)
        bg.use {
            val fut = WorkflowClient.execute<AgentSessionResult> { workflow.execute(context) }
            testEnv.sleep(Duration.ofSeconds(1))
            workflow.assign(AgentAssignment(listOf("t1", "t9999")))
            workflow.submit(TaskSubmission("t1"))
            workflow.submit(TaskSubmission("t9999"))
            val result = fut.get()
            assertEquals(1, result.submissions.size)
            assertTrue(result.submissions.any { sub -> sub.taskId == "t1" })
            assertFalse(result.submissions.any { sub -> sub.taskId == "t999" })
        }
    }

    @Test
    fun testNoEffectiveAssignment(workflow: AgentSessionWorkflow, testEnv: TestWorkflowEnvironment) {
        val tasks = listOf(AgentTask(taskId = "t1", iterationId = "it1"))
        val context = AgentSessionContext(tasks)
        testEnv.start()
        val fut = WorkflowClient.execute<AgentSessionResult> { workflow.execute(context) }
        workflow.assign(AgentAssignment(listOf("t9999")))
        val exc = assertThrows<ExecutionException> { fut.get() }
        assertTrue(exc.cause is WorkflowFailedException)
        assertTrue(exc.cause?.cause is ApplicationFailure)
        val appFailure = exc.cause?.cause as ApplicationFailure
        assertFalse(appFailure.type.contains("Retryable"))
        assertTrue(appFailure.originalMessage.contains("No task assigned to agent"))
    }

    @Test
    fun testDuplicateSubmissionsIgnored(
        workflow: AgentSessionWorkflow,
        worker: Worker,
        testEnv: TestWorkflowEnvironment
    ) {
        val tasks = listOf(
            AgentTask("t1", "it1"),
            AgentTask("t2", "it2")
        )
        val context = AgentSessionContext(eligibleTasks = tasks)
        val bg = FederatedIterationBackground(setOf("it1", "it2"), worker, testEnv)
        bg.use {
            val fut = WorkflowClient.execute<AgentSessionResult> { workflow.execute(context) }
            workflow.assign(AgentAssignment(listOf("t1", "t2")))
            workflow.submit(TaskSubmission("t1"))
            workflow.submit(TaskSubmission("t1"))
            workflow.submit(TaskSubmission("t2"))
            val result = fut.get()
            assertEquals(2, result.submissions.size)
            assertTrue(result.submissions.any { sub -> sub.taskId == "t2" })
        }
    }

    @Test
    fun testGetTasks(
        workflow: AgentSessionWorkflow,
        worker: Worker,
        testEnv: TestWorkflowEnvironment
    ) {
        val tasks = listOf(AgentTask("t1", "it1"), AgentTask("t2", "it2"))
        val context = AgentSessionContext(
            eligibleTasks = tasks,
            startToAssignTimeout = Duration.ofSeconds(0),
            assignToSubmitTimeout = Duration.ofSeconds(0),
        )
        val bg = FederatedIterationBackground(setOf("it1", "it2"), worker, testEnv)
        bg.use {
            WorkflowClient.execute<AgentSessionResult> { workflow.execute(context) }
            val tasks1 = workflow.getTasks(AgentSessionTaskSelector(taskIds = listOf("t1")))
            assertEquals(1, tasks1.tasks.size)
            assertEquals("t1", tasks1.tasks[0].taskId)
            assertEquals("it1", tasks1.tasks[0].iterationId)

            val tasks2 = workflow.getTasks(AgentSessionTaskSelector(taskIds = listOf("t1", "t2")))
            assertEquals(2, tasks2.tasks.size)
            assertTrue(tasks2.tasks.any { "t1" == it.taskId })
            assertTrue(tasks2.tasks.any { "it1" == it.iterationId })
            assertTrue(tasks2.tasks.any { "t2" == it.taskId })
            assertTrue(tasks2.tasks.any { "it2" == it.iterationId })
        }
    }
}
