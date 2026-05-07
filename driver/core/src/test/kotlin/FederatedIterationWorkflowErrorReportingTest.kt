package org.jetbrains.ifed.driver.core

import io.temporal.api.enums.v1.IndexedValueType
import io.temporal.client.WorkflowClient
import io.temporal.testing.TestWorkflowEnvironment
import io.temporal.testing.TestWorkflowExtension
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.assigner.api.http.AgentAbort
import org.jetbrains.ifed.assigner.api.http.ErrorCategory
import org.jetbrains.ifed.assigner.api.http.ErrorPhase
import org.jetbrains.ifed.common.types.AssignSeparationPolicy
import org.jetbrains.ifed.common.types.ComputationPolicy
import org.jetbrains.ifed.common.types.Requirements
import org.jetbrains.ifed.driver.api.http.FederatedTaskResult
import org.jetbrains.ifed.driver.api.temporal.FederatedIterationWorkflow
import org.jetbrains.ifed.driver.api.temporal.FederatedTaskWorkflow
import org.jetbrains.ifed.driver.api.temporal.WorkflowComputation
import org.jetbrains.ifed.driver.api.temporal.WorkflowIteration
import org.jetbrains.ifed.driver.api.temporal.WorkflowTask
import org.jetbrains.ifed.engine.api.common.ComputationEngine
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.executor.api.Constants.Companion.EXECUTION_TASK_QUEUE
import org.jetbrains.ifed.population.Population
import org.jetbrains.ifed.population.VersionRange
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import java.nio.file.Path
import java.time.Duration

/**
 * Integration tests for [FederatedIterationWorkflowImpl] abort-accumulation:
 *   - abort signal → state accumulation → observable via [FederatedIterationWorkflow.getAbortStats]
 *   - category-bucket aggregation
 *   - 1000-report cap
 *
 * Parent-level aggregation (iteration → task workflow rollup) is covered by
 * [FederatedTaskWorkflowErrorReportingTest], which exercises `reportIterationAborts`
 * directly. The iteration workflow signals the parent eagerly on every `abort`,
 * so mid-iteration stats are visible on both the child and the parent.
 */
class FederatedIterationWorkflowErrorReportingTest {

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

    // ---- helpers -----------------------------------------------------------

    private fun makeTask() = WorkflowTask(
        population = Population(
            name = "test/pop",
            cardinality = 1,
            version = VersionRange.of("1.0.0"),
        ),
        engine = ComputationEngine(type = ExecutionEngineType.TFF),
        workDir = "/tmp/federated",
        serverPlan = ArtifactReference("", ""),
        agentPlan = ArtifactReference("agent_plan.pb", "checksum"),
        sourceState = ArtifactReference("src", ""),
        policy = ComputationPolicy(emptyList(), AssignSeparationPolicy(0), Requirements()),
        iterationCount = 1L,
        storage = ArtifactStorageSpec.Fs(rootDir = Path.of("")),
        accessTtl = Duration.ofMinutes(10),
    )

    private fun makeReport(
        agentId: String = "agent-01",
        phase: ErrorPhase = ErrorPhase.FEDERATE,
        category: ErrorCategory = ErrorCategory.NETWORK,
        taskId: String = "task-err",
        iterationId: String = "iter-01",
    ) = AgentAbort(
        agentId = agentId,
        taskId = taskId,
        iterationId = iterationId,
        iterationNumber = 1L,
        population = "test/pop",
        phase = phase,
        category = category,
        timestamp = System.currentTimeMillis(),
    )

    // ---- Test 1: aborts aggregate by phase, category, and distinct agents --

    /**
     * One workflow run sends a mix of aborts spanning multiple phases, categories,
     * and agent ids (with one repeat). The accumulator must correctly tally:
     *   - totalReports (sum of all signals)
     *   - distinctFailedAgents (set size, not count)
     *   - countsByPhase / countsByCategory (per-bucket sums)
     *   - distinctAgentIds (sorted, deduplicated)
     *   - phases/categories never reported are absent
     */
    @Test
    fun `aborts aggregate by phase, category, and distinct agents`(
        testEnv: TestWorkflowEnvironment,
        worker: io.temporal.worker.Worker,
        workflow: FederatedTaskWorkflow,
    ) = runTest {
        val execWorker = testEnv.newWorker(EXECUTION_TASK_QUEUE)
        execWorker.registerActivitiesImplementations(executorMock)
        testEnv.start()

        val task = makeTask()
        WorkflowClient.execute<FederatedTaskResult> { workflow.execute(task) }
        testEnv.sleep(Duration.ofSeconds(2))

        val childStub = findIterationWorkflow(testEnv)
        val entries = listOf(
            // 3 PROPOSE/NETWORK from a, b, c
            makeReport(agentId = "agent-a", phase = ErrorPhase.PROPOSE, category = ErrorCategory.NETWORK),
            makeReport(agentId = "agent-b", phase = ErrorPhase.PROPOSE, category = ErrorCategory.NETWORK),
            makeReport(agentId = "agent-c", phase = ErrorPhase.PROPOSE, category = ErrorCategory.NETWORK),
            // 2 SUBMIT/TIMEOUT — agent-a repeats, agent-b repeats (distinct agent count must stay 3)
            makeReport(agentId = "agent-a", phase = ErrorPhase.SUBMIT, category = ErrorCategory.TIMEOUT),
            makeReport(agentId = "agent-b", phase = ErrorPhase.SUBMIT, category = ErrorCategory.TIMEOUT),
            // 1 FEDERATE/ENGINE_CRASH — fourth distinct agent
            makeReport(agentId = "agent-d", phase = ErrorPhase.FEDERATE, category = ErrorCategory.ENGINE_CRASH),
            // 1 FEDERATE/OUT_OF_MEMORY — fifth distinct agent
            makeReport(agentId = "agent-e", phase = ErrorPhase.FEDERATE, category = ErrorCategory.OUT_OF_MEMORY),
        )
        for (entry in entries) childStub.abort(entry)
        testEnv.sleep(Duration.ofSeconds(1))

        val iterStats = childStub.getAbortStats()
        assertEquals(7, iterStats.totalReports)
        assertEquals(5, iterStats.distinctFailedAgents)
        assertEquals(3, iterStats.countsByPhase[ErrorPhase.PROPOSE])
        assertEquals(2, iterStats.countsByPhase[ErrorPhase.SUBMIT])
        assertEquals(2, iterStats.countsByPhase[ErrorPhase.FEDERATE])
        assertEquals(3, iterStats.countsByCategory[ErrorCategory.NETWORK])
        assertEquals(2, iterStats.countsByCategory[ErrorCategory.TIMEOUT])
        assertEquals(1, iterStats.countsByCategory[ErrorCategory.ENGINE_CRASH])
        assertEquals(1, iterStats.countsByCategory[ErrorCategory.OUT_OF_MEMORY])
        assertEquals(listOf("agent-a", "agent-b", "agent-c", "agent-d", "agent-e"), iterStats.distinctAgentIds)
        // Untouched phases/categories must be absent
        assertTrue(ErrorPhase.UPLOAD !in iterStats.countsByPhase)
        assertTrue(ErrorCategory.CHECKSUM_FAILED !in iterStats.countsByCategory)
    }

    // ---- Test 2: cap at 1000 raw reports -----------------------------------

    /**
     * Flood the iteration with 1100 `abort` signals (100 over the cap). Assert
     * the workflow does not crash and `totalReports` stays pinned at 1000.
     */
    @Test
    fun `cap at 1000 raw reports — workflow does not crash`(
        testEnv: TestWorkflowEnvironment,
        worker: io.temporal.worker.Worker,
        workflow: FederatedTaskWorkflow,
    ) = runTest {
        val execWorker = testEnv.newWorker(EXECUTION_TASK_QUEUE)
        execWorker.registerActivitiesImplementations(executorMock)
        testEnv.start()

        val task = makeTask()
        WorkflowClient.execute<FederatedTaskResult> { workflow.execute(task) }
        testEnv.sleep(Duration.ofSeconds(2))

        val childStub = findIterationWorkflow(testEnv)
        for (i in 1..1100) {
            childStub.abort(makeReport(agentId = "agent-$i"))
        }
        testEnv.sleep(Duration.ofSeconds(2))

        val iterStats = childStub.getAbortStats()
        assertEquals(1000, iterStats.totalReports) {
            "Expected totalReports capped at 1000 but got ${iterStats.totalReports}"
        }
    }

    // ---- helpers -----------------------------------------------------------

    /**
     * Finds the single [FederatedIterationWorkflow] child workflow running in the
     * test environment by scanning open workflow executions.
     *
     * In the Temporal test server, [io.temporal.api.workflowservice.v1.WorkflowServiceGrpc]
     * exposes [listOpenWorkflowExecutions]. The child workflow type name is the simple
     * class name of the implementation registered with the worker
     * ([FederatedIterationWorkflowImpl]).
     */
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
        // The child workflow type is registered as FederatedIterationWorkflowImpl (simple name).
        // We filter out the parent task workflow by looking for the iteration workflow type.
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
