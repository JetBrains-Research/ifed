package org.jetbrains.ifed.driver.core

import io.temporal.api.enums.v1.IndexedValueType
import io.temporal.client.WorkflowClient
import io.temporal.testing.TestWorkflowEnvironment
import io.temporal.testing.TestWorkflowExtension
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.assigner.api.http.AgentProposal
import org.jetbrains.ifed.assigner.api.http.AgentSubmission
import org.jetbrains.ifed.common.types.AssignSeparationPolicy
import org.jetbrains.ifed.common.types.ComputationPolicy
import org.jetbrains.ifed.common.types.Requirements
import org.jetbrains.ifed.driver.api.http.FederatedTaskResult
import org.jetbrains.ifed.driver.api.http.IterationPhase
import org.jetbrains.ifed.driver.api.temporal.FederatedIterationWorkflow
import org.jetbrains.ifed.driver.api.temporal.FederatedTaskWorkflow
import org.jetbrains.ifed.driver.api.temporal.WorkflowTask
import org.jetbrains.ifed.engine.api.common.ComputationEngine
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.executor.api.Constants.Companion.EXECUTION_TASK_QUEUE
import org.jetbrains.ifed.population.Population
import org.jetbrains.ifed.population.VersionRange
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import java.nio.file.Path
import java.time.Duration

/**
 * Covers mid-FEDERATE progress visibility: the iteration workflow must report each
 * submission to the parent while the phase is still running, so `ifed task run` shows a
 * live counter instead of a frozen `0/N`.
 *
 * Percentage arithmetic is covered by [TaskProgressCalculationTest]; this exercises the
 * signal path (child submission → throttled parent signal → parent `getProgress`).
 */
class FederatedIterationProgressTest {

    private val executorMock = mockExecutionActivity()

    @RegisterExtension
    val testWorkflowExtension: TestWorkflowExtension = TestWorkflowExtension.newBuilder()
        .registerSearchAttribute(
            org.jetbrains.ifed.driver.api.temporal.Constants.SA_ASSIGNABLE,
            IndexedValueType.INDEXED_VALUE_TYPE_BOOL
        )
        .registerSearchAttribute(
            org.jetbrains.ifed.driver.api.temporal.Constants.SA_POPULATION,
            IndexedValueType.INDEXED_VALUE_TYPE_TEXT
        )
        .registerWorkflowImplementationTypes(
            FederatedTaskWorkflowImpl::class.java,
            FederatedIterationWorkflowImpl::class.java,
        )
        .setDoNotStart(true)
        .build()

    private fun makeTask(cardinality: Int) = WorkflowTask(
        population = Population(
            name = "test/pop",
            cardinality = cardinality,
            version = VersionRange.of("1.0.0"),
        ),
        engine = ComputationEngine(type = ExecutionEngineType.KOTLIN),
        workDir = "/tmp/federated",
        serverPlan = ArtifactReference("", ""),
        agentPlan = ArtifactReference("agent_plan.pb", "checksum"),
        sourceState = ArtifactReference("src", ""),
        policy = ComputationPolicy(emptyList(), AssignSeparationPolicy(0), Requirements()),
        iterationCount = 1L,
        storage = ArtifactStorageSpec.Fs(rootDir = Path.of("")),
        accessTtl = Duration.ofMinutes(10),
        metrics = null,
    )

    @Test
    fun `parent sees each submission while FEDERATE is still running`(
        testEnv: TestWorkflowEnvironment,
        worker: io.temporal.worker.Worker,
        workflow: FederatedTaskWorkflow,
    ) = runTest {
        val execWorker = testEnv.newWorker(EXECUTION_TASK_QUEUE)
        execWorker.registerActivitiesImplementations(executorMock)
        testEnv.start()

        WorkflowClient.execute<FederatedTaskResult> { workflow.execute(makeTask(cardinality = 3)) }
        testEnv.sleep(Duration.ofSeconds(2))

        val child = findIterationWorkflow(testEnv)
        val agents = listOf("agent-a", "agent-b", "agent-c")

        // All proposals must land before collectSubmissions starts draining the queue.
        for (agent in agents) {
            child.propose(AgentProposal(agentId = agent, iterationId = "iter-01", sizeMb = 1))
        }
        // Past PROGRESS_SIGNAL_INTERVAL_MS since the FEDERATE-start signal, but well inside
        // proposeToSubmitTimeout (10s + maxSizeMb), so the submission round stays open.
        testEnv.sleep(Duration.ofSeconds(2))

        val atFederateStart = workflow.getProgress()
        assertEquals(IterationPhase.FEDERATE, atFederateStart.phase)
        assertEquals(0, atFederateStart.submissionsReceived)
        assertEquals(3, atFederateStart.submissionsExpected)

        child.submit(AgentSubmission(agentId = "agent-a", iterationId = "iter-01", checksum = "c1"))
        testEnv.sleep(Duration.ofSeconds(2))
        assertEquals(1, workflow.getProgress().submissionsReceived)

        child.submit(AgentSubmission(agentId = "agent-b", iterationId = "iter-01", checksum = "c2"))
        testEnv.sleep(Duration.ofSeconds(2))
        val partial = workflow.getProgress()
        assertEquals(2, partial.submissionsReceived)
        assertEquals(IterationPhase.FEDERATE, partial.phase)
    }

    @Test
    fun `submissionsExpected is seeded from cardinality before any child signal`(
        testEnv: TestWorkflowEnvironment,
        worker: io.temporal.worker.Worker,
        workflow: FederatedTaskWorkflow,
    ) = runTest {
        val execWorker = testEnv.newWorker(EXECUTION_TASK_QUEUE)
        execWorker.registerActivitiesImplementations(executorMock)
        testEnv.start()

        WorkflowClient.execute<FederatedTaskResult> { workflow.execute(makeTask(cardinality = 7)) }
        testEnv.sleep(Duration.ofSeconds(2))

        // The percentage denominator depends on this being stable from the task's start,
        // not only once the child reports it.
        assertEquals(7, workflow.getProgress().submissionsExpected)
    }

    private fun findIterationWorkflow(
        testEnv: TestWorkflowEnvironment,
    ): FederatedIterationWorkflow {
        val client = testEnv.workflowClient
        val request = io.temporal.api.workflowservice.v1.ListOpenWorkflowExecutionsRequest
            .newBuilder()
            .setNamespace(client.options.namespace)
            .setMaximumPageSize(100)
            .build()
        val executions = client.workflowServiceStubs.blockingStub()
            .listOpenWorkflowExecutions(request)
            .executionsList
        val iterExecution = executions.firstOrNull { info ->
            val name = info.type.name
            name == FederatedIterationWorkflowImpl::class.java.simpleName ||
                (name.contains("Iteration") && !name.contains("Task"))
        } ?: error(
            "Could not find iteration workflow in test environment. " +
                "Open workflows: ${executions.map { it.type.name + "/" + it.execution.workflowId }}"
        )
        return client.newWorkflowStub(
            FederatedIterationWorkflow::class.java,
            iterExecution.execution.workflowId,
        )
    }
}
