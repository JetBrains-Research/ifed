package org.jetbrains.ifed.driver.core

import io.temporal.testing.TestWorkflowEnvironment
import io.temporal.testing.TestWorkflowExtension
import io.temporal.worker.Worker
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.driver.api.*
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertNotNull
import org.junit.jupiter.api.extension.RegisterExtension

//import kotlin.test.assertEquals
//import kotlin.test.assertNotNull

// todo: move to separate file
class MockFederatedIterationWorkflowImpl : FederatedIterationWorkflow {
    override fun execute(iteration: FederatedIteration): FederatedIterationResult {
        // Simulate successful iteration execution
        return FederatedIterationResult(
            targetCheckpoint = iteration.computation.targetCheckpoint
        )
    }

    override fun assignAgent(agent: AssignedAgent) {
        // No-op for testing
    }

    override fun submitAgent(submission: AgentIterationSubmission) {
        // No-op for testing
    }

    override fun getAssignment(agent: AssignedAgent): IterationAssignment {
        throw UnsupportedOperationException("Not used in task workflow tests")
    }
}

class FederatedTaskWorkflowTest {
    @RegisterExtension
    val testWorkflowExtension: TestWorkflowExtension = TestWorkflowExtension.newBuilder()
        //.setDoNotStart(true)
        .registerWorkflowImplementationTypes(
            FederatedTaskWorkflowImpl::class.java,
            MockFederatedIterationWorkflowImpl::class.java
        )
        .build()

    /*@BeforeEach
    fun setUp() {
        testEnv = testWorkflowExtension.testEnvironment
        worker = testEnv.newWorker(Queues.DRIVER_TASKS)

        // Register the workflow implementation
        worker.registerWorkflowImplementationTypes(FederatedTaskWorkflowImpl::class.java)

        // Create mock for child workflow
        mockIterationWorkflow = mock()
        worker.registerWorkflowImplementationTypes(
            MockFederatedIterationWorkflowImpl::class.java
        )
    }

    @AfterEach
    fun tearDown() {
        testEnv.close()
    }*/

    @Test
    fun testExecuteSingleIteration(
        testEnv: TestWorkflowEnvironment,
        worker: Worker,
        workflow: FederatedTaskWorkflow
    ) {
        //testEnv.start()
        val task = FederatedTask(
            population = Population("test", Range(1, 10)),
            computation = Computation(
                plan = ArtifactReference("plan"),
                sourceCheckpoint = ArtifactReference("source"),
                targetCheckpoint = ArtifactReference("target"),
                workDir = "/tmp/federated"
            ),
            iterationCount = 1
        )

        val result = workflow.execute(task)

        assertNotNull(result)
        assertEquals("yura", result.targetCheckpoint.path)
    }

    /*@Test
    fun `should execute multiple iterations with checkpoint propagation`() {
        // Given
        val sourceCheckpoint = createArtifactReference("initial-source")
        val finalTargetCheckpoint = createArtifactReference("final-target")
        val iterationCount = 3
        val task = createFederatedTask(
            iterationCount = iterationCount,
            sourceCheckpoint = sourceCheckpoint,
            targetCheckpoint = finalTargetCheckpoint
        )

        testEnv.start()

        // When
        val client = testEnv.workflowClient
        val workflow = client.newWorkflowStub(
            FederatedTaskWorkflow::class.java,
            WorkflowOptions.newBuilder()
                .setTaskQueue(Queues.DRIVER_TASKS)
                .build()
        )

        val result = workflow.execute(task)

        // Then
        assertNotNull(result)
        assertEquals(finalTargetCheckpoint.path, result.targetCheckpoint.path)
    }

    @Test
    fun `should create correct temp directories for each iteration`() {
        // Given
        val task = createFederatedTask(
            iterationCount = 2,
            tempDir = "/base/temp"
        )

        testEnv.start()

        // When
        val client = testEnv.workflowClient
        val workflow = client.newWorkflowStub(
            FederatedTaskWorkflow::class.java,
            WorkflowOptions.newBuilder()
                .setTaskQueue(Queues.DRIVER_TASKS)
                .build()
        )

        workflow.execute(task)

        // Then - verify through execution (workflow completes without errors)
        // The temp directories follow pattern: ${task.computation.tempDir}/t/${taskId}/i/$i
    }

    @Test
    fun `should use intermediate checkpoints for non-final iterations`() {
        // Given
        val sourceCheckpoint = createArtifactReference("source")
        val targetCheckpoint = createArtifactReference("final-target")
        val task = createFederatedTask(
            iterationCount = 2,
            sourceCheckpoint = sourceCheckpoint,
            targetCheckpoint = targetCheckpoint,
            tempDir = "/temp"
        )

        testEnv.start()

        // When
        val client = testEnv.workflowClient
        val workflow = client.newWorkflowStub(
            FederatedTaskWorkflow::class.java,
            WorkflowOptions.newBuilder()
                .setTaskQueue(Queues.DRIVER_TASKS)
                .build()
        )

        val result = workflow.execute(task)

        // Then
        assertNotNull(result)
        // Final iteration should use the target checkpoint path
        assertEquals(targetCheckpoint.path, result.targetCheckpoint.path)
    }*/
}