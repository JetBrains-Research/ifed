package org.jetbrains.ifed.driver.core

import io.temporal.api.enums.v1.IndexedValueType
import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowFailedException
import io.temporal.client.WorkflowStub
import io.temporal.testing.TestWorkflowEnvironment
import io.temporal.testing.TestWorkflowExtension
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.aggregator.api.AggregationTask
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.driver.api.*
import org.jetbrains.ifed.driver.api.IntRange
import org.jetbrains.ifed.engine.api.ComputationEngine
import org.jetbrains.ifed.engine.api.ComputationEngineType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.extension.RegisterExtension
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import java.time.Duration
import java.util.concurrent.ExecutionException

class FederatedIterationWorkflowTest {
    private val aggregationMock = mockAggregationActivity()

    @RegisterExtension
    val testWorkflowExtension: TestWorkflowExtension = TestWorkflowExtension.newBuilder()
        .registerSearchAttribute(Constants.SA_ASSIGNABLE, IndexedValueType.INDEXED_VALUE_TYPE_BOOL)
        .registerSearchAttribute(Constants.SA_POPULATION, IndexedValueType.INDEXED_VALUE_TYPE_TEXT)
        .registerWorkflowImplementationTypes(FederatedIterationWorkflowImpl::class.java)
        .setActivityImplementations(aggregationMock)
        // for debug uncomment:
        // .setWorkerOptions(WorkerOptions.newBuilder().setDefaultDeadlockDetectionTimeout(60000).build())
        // .setUseTimeskipping(false)
        .build()

    fun isAssignable(workflow: FederatedIterationWorkflow): Boolean =
        WorkflowStub.fromTyped(workflow).describe().typedSearchAttributes.get(SearchAttrs.ASSIGNABLE) == true


    suspend fun waitUntilAssignable(workflow: FederatedIterationWorkflow) {
        while (!isAssignable(workflow)) {
            delay(100)
        }
    }

    suspend fun waitWhileAssignable(workflow: FederatedIterationWorkflow) {
        while (isAssignable(workflow)) {
            delay(100)
        }
    }

    @Test
    fun testParametersPassing(workflow: FederatedIterationWorkflow) = runTest {
        val iteration = FederatedIteration(
            taskId = "test-task",
            iterationNumber = 4,
            population = Population(name = "pop", cardinality = IntRange(min = 1, max = 1)),
            computation = Computation(
                plan = ArtifactReference("plan.pb"),
                engine = ComputationEngine(type = ComputationEngineType.TFF),
                sourceCheckpoint = ArtifactReference("source/cp"),
                targetCheckpoint = ArtifactReference("target/cp"),
                workDir = "work",
            ),
        )

        val resultFuture = WorkflowClient.execute<FederatedIterationResult> { workflow.execute(iteration) }
        waitUntilAssignable(workflow)
        workflow.assignAgent(AssignedAgent("a1"))
        waitWhileAssignable(workflow)
        val submission = AgentIterationSubmission("a1", ArtifactReference("a1/cp"))
        workflow.submitAgent(submission)

        val result = resultFuture.get()
        assertEquals("target/cp", result.targetCheckpoint.path)
        val captor = argumentCaptor<AggregationTask>()
        verify(aggregationMock, times(1)).aggregate(captor.capture())
        captor.allValues[0].let {
            assertEquals("test-task", it.federatedTaskId)
            assertEquals(4, it.federatedIterationNumber)
            assertEquals(1, it.sourceCheckpoints.refs.size)
            assertEquals("a1/cp", it.sourceCheckpoints.refs[0].path)
            assertEquals("target/cp", it.targetCheckpoint.path)
            assertEquals("plan.pb", it.plan.path)
            assertEquals(ComputationEngineType.TFF, it.engine.type)
        }

        val populationSA = WorkflowStub.fromTyped(workflow).describe().typedSearchAttributes.get(SearchAttrs.POPULATION)
        assertEquals("pop", populationSA)
    }

    @Test
    fun testMultipleAgents(workflow: FederatedIterationWorkflow) = runTest {
        val iteration = FederatedIteration(
            population = Population(cardinality = IntRange(min = 2, max = 2)),
        )

        val resultFuture = WorkflowClient.execute<FederatedIterationResult> { workflow.execute(iteration) }
        waitUntilAssignable(workflow)
        workflow.assignAgent(AssignedAgent("a1"))
        workflow.assignAgent(AssignedAgent("a2"))
        waitWhileAssignable(workflow)
        val sub1 = AgentIterationSubmission("a1", ArtifactReference("a1/cp"))
        val sub2 = AgentIterationSubmission("a2", ArtifactReference("a2/cp"))
        workflow.submitAgent(sub1)
        workflow.submitAgent(sub2)

        resultFuture.get()
        val captor = argumentCaptor<AggregationTask>()
        verify(aggregationMock, times(1)).aggregate(captor.capture())
        captor.allValues[0].let {
            assertEquals(2, it.sourceCheckpoints.refs.size)
            assertEquals("a1/cp", it.sourceCheckpoints.refs[0].path)
            assertEquals("a2/cp", it.sourceCheckpoints.refs[1].path)
        }
    }

    @Test
    fun testInvalidPopulationCardinality(workflow: FederatedIterationWorkflow) = runTest {
        FederatedIteration(population = Population(cardinality = IntRange(min = 3, max = 2))).also {
            assertThrows<WorkflowFailedException> { workflow.execute(it) }
        }

        FederatedIteration(population = Population(cardinality = IntRange(min = 0, max = 0))).also {
            assertThrows<WorkflowFailedException> { workflow.execute(it) }
        }
    }

    @Test
    fun testLackOfAgentsToAssign(workflow: FederatedIterationWorkflow) = runTest {
        val iteration = FederatedIteration(
            population = Population(cardinality = IntRange(min = 1, max = 1)),
            computation = Computation(startToAssignTimeout = Duration.ofMillis(0))
        )

        assertThrows<WorkflowFailedException> { workflow.execute(iteration) }
    }

    @Test
    fun testLackOfAgentsToSubmit(workflow: FederatedIterationWorkflow) = runTest {
        val iteration = FederatedIteration(
            population = Population(cardinality = IntRange(min = 1, max = 1)),
            computation = Computation(assignToSubmitTimeout = Duration.ofMillis(0))
        )

        val resultFuture = WorkflowClient.execute<FederatedIterationResult> { workflow.execute(iteration) }
        waitUntilAssignable(workflow)
        workflow.assignAgent(AssignedAgent("a1"))
        assertThrows<ExecutionException> { resultFuture.get() }
    }

    @Test
    fun testFirstWinner(workflow: FederatedIterationWorkflow) = runTest {
        val iteration = FederatedIteration(population = Population(cardinality = IntRange(min = 1, max = 1)))
        val resultFuture = WorkflowClient.execute<FederatedIterationResult> { workflow.execute(iteration) }
        waitUntilAssignable(workflow)
        workflow.assignAgent(AssignedAgent("a1"))
        workflow.assignAgent(AssignedAgent("a2"))
        workflow.submitAgent(
            AgentIterationSubmission("a1", ArtifactReference("a1/cp"))
        )
        workflow.submitAgent(
            AgentIterationSubmission("a2", ArtifactReference("a2/cp"))
        )
        resultFuture.get()
        val captor = argumentCaptor<AggregationTask>()
        verify(aggregationMock, times(1)).aggregate(captor.capture())
        captor.allValues[0].let {
            assertEquals(1, it.sourceCheckpoints.refs.size)
            assertEquals("a1/cp", it.sourceCheckpoints.refs[0].path)
        }
    }

    @Test
    fun testGetAssignment(workflow: FederatedIterationWorkflow, testEnv: TestWorkflowEnvironment) {
        val iteration = FederatedIteration(
            population = Population(cardinality = IntRange(min = 1, max = 1)),
            computation = Computation(
                plan = ArtifactReference("plan.pb"),
                engine = ComputationEngine(type = ComputationEngineType.TFF),
                sourceCheckpoint = ArtifactReference("source/cp"),
                targetCheckpoint = ArtifactReference("target/cp"),
                workDir = "work",
            ),
        )

        val resultFuture = WorkflowClient.execute<FederatedIterationResult> { workflow.execute(iteration) }
        testEnv.sleep(Duration.ofMillis(200))
        val assignment = workflow.getAssignment(AssignedAgent("a1"))
        assertEquals("source/cp", assignment.sourceCheckpoint.path)
        assertEquals("work/a1/checkpoint", assignment.targetCheckpoint.path)
        assertEquals("plan.pb", assignment.plan.path)
        assertEquals(ComputationEngineType.TFF, assignment.engine.type)
        assertThrows<ExecutionException> { resultFuture.get() }
    }

    @Test
    fun testMultipleRounds(workflow: FederatedIterationWorkflow) = runTest {
        val iteration = FederatedIteration(
            population = Population(cardinality = IntRange(min = 2, max = 3)),
            computation = Computation(
                startToAssignTimeout = Duration.ofMillis(100),
                assignToSubmitTimeout = Duration.ofMillis(100)
            )
        )
        val submission1 = AgentIterationSubmission("a1", ArtifactReference("a1/cp"))
        val submission4 = AgentIterationSubmission("a4", ArtifactReference("a4/cp"))

        val resultFuture = WorkflowClient.execute<FederatedIterationResult> { workflow.execute(iteration) }
        waitUntilAssignable(workflow)
        // first round
        workflow.assignAgent(AssignedAgent("a1"))
        workflow.assignAgent(AssignedAgent("a2"))
        workflow.assignAgent(AssignedAgent("a3"))
        waitWhileAssignable(workflow)
        workflow.submitAgent(submission1)

        // a2 & a3 have died
        waitUntilAssignable(workflow)
        workflow.assignAgent(AssignedAgent("a4"))
        //workflow.assignAgent(AssignedAgent("a5"))
        waitWhileAssignable(workflow)
        workflow.submitAgent(submission4)

        resultFuture.get()
        val captor = argumentCaptor<AggregationTask>()
        verify(aggregationMock, times(1)).aggregate(captor.capture())
        captor.allValues[0].let {
            assertEquals(2, it.sourceCheckpoints.refs.size)
            assertEquals("a1/cp", it.sourceCheckpoints.refs[0].path)
            assertEquals("a4/cp", it.sourceCheckpoints.refs[1].path)
        }
    }
}