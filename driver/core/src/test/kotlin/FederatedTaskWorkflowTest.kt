package org.jetbrains.ifed.driver.core

import io.temporal.api.enums.v1.IndexedValueType
import io.temporal.client.WorkflowStub
import io.temporal.testing.TestWorkflowEnvironment
import io.temporal.testing.TestWorkflowExtension
import io.temporal.worker.Worker
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.driver.api.*
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.times
import org.mockito.kotlin.verify

class FederatedTaskWorkflowTest {
    @RegisterExtension
    val testWorkflowExtension: TestWorkflowExtension = TestWorkflowExtension.newBuilder()
        .registerWorkflowImplementationTypes(FederatedTaskWorkflowImpl::class.java)
        .setDoNotStart(true)
        .registerSearchAttribute(Constants.SA_POPULATION, IndexedValueType.INDEXED_VALUE_TYPE_TEXT)
        // for debug uncomment:
        // .setWorkerOptions(WorkerOptions.newBuilder().setDefaultDeadlockDetectionTimeout(60000).build())
        // .setUseTimeskipping(false)
        .build()

    @Test
    fun testExecuteSingleIteration(testEnv: TestWorkflowEnvironment, worker: Worker, workflow: FederatedTaskWorkflow) {
        val iterationMock = mockFederatedIterationWorkflow(worker).also { testEnv.start() }
        val task = FederatedTask(
            population = Population("population"),
            computation = Computation(
                plan = ArtifactReference("plan"),
                sourceCheckpoint = ArtifactReference("source"),
                targetCheckpoint = ArtifactReference("target"),
                workDir = "/tmp/federated"
            ),
            iterationCount = 1
        )

        val result = workflow.execute(task)
        assertEquals("target", result.targetCheckpoint.path)

        val captor = argumentCaptor<FederatedIteration>()
        verify(iterationMock, times(1)).execute(captor.capture())

        val w = WorkflowStub.fromTyped(workflow).execution.workflowId
        captor.allValues[0].let {
            assertEquals("population", it.population.name)
            assertEquals("plan", it.computation.plan.path)
            assertEquals("source", it.computation.sourceCheckpoint.path)
            assertEquals("/tmp/federated/$w/1", it.computation.workDir)
        }
    }

    // todo: test search by search attr

    @Test
    fun testExecuteMultipleIterations(
        testEnv: TestWorkflowEnvironment,
        worker: Worker,
        workflow: FederatedTaskWorkflow
    ) {
        val iterationMock = mockFederatedIterationWorkflow(worker).also { testEnv.start() }
        val task = FederatedTask(
            computation = Computation(
                sourceCheckpoint = ArtifactReference("source"),
                targetCheckpoint = ArtifactReference("target"),
                workDir = "/tmp/federated"
            ),
            iterationCount = 2
        )

        val result = workflow.execute(task)
        assertEquals("target", result.targetCheckpoint.path)
        val captor = argumentCaptor<FederatedIteration>()
        verify(iterationMock, times(2)).execute(captor.capture())

        val w = WorkflowStub.fromTyped(workflow).execution.workflowId
        captor.allValues[0].let {
            assertEquals("/tmp/federated/$w/1", it.computation.workDir)
            assertEquals("source", it.computation.sourceCheckpoint.path)
            assertEquals("/tmp/federated/$w/1/checkpoint", it.computation.targetCheckpoint.path)
        }

        captor.allValues[1].let {
            assertEquals("/tmp/federated/$w/2", it.computation.workDir)
            assertEquals("/tmp/federated/$w/1/checkpoint", it.computation.sourceCheckpoint.path)
            assertEquals("target", it.computation.targetCheckpoint.path)
        }
    }
}