package org.jetbrains.ifed.driver.core

import io.temporal.api.enums.v1.IndexedValueType
import io.temporal.client.WorkflowClient
import io.temporal.testing.TestWorkflowEnvironment
import io.temporal.testing.TestWorkflowExtension
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.engine.api.common.*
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
        reason = FailureReason.UNKNOWN,
        stage = ExecutionStage.UNKNOWN,
      context = null,
    )

    // ---- Test 1: single report accumulated in child workflow --------------

    /**
     * Start a [FederatedTaskWorkflowImpl] (which spawns a [FederatedIterationWorkflowImpl]
     * as a child). Send one `abort` signal, then query the child's `getAbortStats()`
     * and assert the accumulated state. Parent signaling happens only when the
     * iteration completes; mid-iteration we query the child directly.
     */
    @Test
    fun `single abort accumulated in child workflow`(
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
        val context = FailureContext(SourceLocation("plan.py", "source", 12), listOf(FieldObservation(
            DiagnosticField(DiagnosticSubject.SOURCE_OUTPUT, null, "x"), null, TensorDescription(DiagnosticType.FLOAT32, listOf(123, 4)))))
        childStub.abort(makeReport(agentId = "agent-a").copy(context = context))
        testEnv.sleep(Duration.ofSeconds(1))

        val iterStats = childStub.getAbortStats()
        assertEquals(context.location, iterStats.diagnostics!!.single().location)
        assertEquals(context.fields, iterStats.diagnostics!!.single().examples!!.single().fields)
        assertEquals(1, iterStats.totalReports)
        assertEquals(1, iterStats.distinctFailedAgents)
        assertTrue(iterStats.countsByPhase.containsKey(ErrorPhase.FEDERATE))
        assertTrue(iterStats.countsByCategory.containsKey(ErrorCategory.NETWORK))
    }

    // ---- Test 2: phase + agent aggregation --------------------------------

    @Test
    fun `multiple aborts aggregated with correct phase counts and distinct agents`(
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
            makeReport(agentId = "agent-a", phase = ErrorPhase.PROPOSE, category = ErrorCategory.NETWORK),
            makeReport(agentId = "agent-b", phase = ErrorPhase.PROPOSE, category = ErrorCategory.NETWORK),
            makeReport(agentId = "agent-c", phase = ErrorPhase.PROPOSE, category = ErrorCategory.NETWORK),
            makeReport(agentId = "agent-a", phase = ErrorPhase.SUBMIT, category = ErrorCategory.TIMEOUT),
            makeReport(agentId = "agent-b", phase = ErrorPhase.SUBMIT, category = ErrorCategory.TIMEOUT),
        )
        for (entry in entries) childStub.abort(entry)
        testEnv.sleep(Duration.ofSeconds(1))

        val iterStats = childStub.getAbortStats()
        assertEquals(5, iterStats.diagnostics.orEmpty().sumOf { it.count })
        assertEquals(5, iterStats.totalReports)
        assertEquals(3, iterStats.distinctFailedAgents)
        assertEquals(3, iterStats.countsByPhase[ErrorPhase.PROPOSE])
        assertEquals(2, iterStats.countsByPhase[ErrorPhase.SUBMIT])
        assertEquals(3, iterStats.countsByCategory[ErrorCategory.NETWORK])
        assertEquals(2, iterStats.countsByCategory[ErrorCategory.TIMEOUT])
        assertEquals(listOf("agent-a", "agent-b", "agent-c"), iterStats.distinctAgentIds)
    }

    // ---- Test 3: category aggregation across distinct categories -----------

    @Test
    fun `countsByCategory aggregates reports by category`(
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
            makeReport(agentId = "agent-1", category = ErrorCategory.NETWORK),
            makeReport(agentId = "agent-2", category = ErrorCategory.NETWORK),
            makeReport(agentId = "agent-3", category = ErrorCategory.NETWORK),
            makeReport(agentId = "agent-4", category = ErrorCategory.ENGINE_CRASH)
                .copy(reason = FailureReason.WORKER_EXIT_UNKNOWN, stage = ExecutionStage.TRAINING),
            makeReport(agentId = "agent-5", category = ErrorCategory.TIMEOUT),
            makeReport(agentId = "agent-6", category = ErrorCategory.TIMEOUT),
            makeReport(agentId = "agent-7", category = ErrorCategory.OUT_OF_MEMORY),
        )
        for (entry in entries) childStub.abort(entry)
        testEnv.sleep(Duration.ofSeconds(1))

        val iterStats = childStub.getAbortStats()
        assertEquals(3, iterStats.countsByCategory[ErrorCategory.NETWORK])
        assertEquals(1, iterStats.countsByCategory[ErrorCategory.ENGINE_CRASH])
        assertTrue(iterStats.diagnostics.orEmpty().any {
            it.reason == FailureReason.WORKER_EXIT_UNKNOWN && it.stage == ExecutionStage.TRAINING && it.count == 1
        })
        assertEquals(2, iterStats.countsByCategory[ErrorCategory.TIMEOUT])
        assertEquals(1, iterStats.countsByCategory[ErrorCategory.OUT_OF_MEMORY])
        assertTrue(ErrorCategory.CHECKSUM_FAILED !in iterStats.countsByCategory)
    }

    // ---- Test 4: cap at 1000 raw reports -----------------------------------

    /**
     * Flood the iteration with 1010 `abort` signals (10 over the cap). Assert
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
        for (i in 1..1010) {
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
