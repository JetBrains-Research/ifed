package org.jetbrains.ifed.driver.core

import io.temporal.api.enums.v1.IndexedValueType
import io.temporal.client.WorkflowClient
import io.temporal.testing.TestWorkflowEnvironment
import io.temporal.testing.TestWorkflowExtension
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.assigner.api.http.AgentErrorReport
import org.jetbrains.ifed.assigner.api.http.ErrorPhase
import org.jetbrains.ifed.common.types.AssignSeparationPolicy
import org.jetbrains.ifed.common.types.ComputationPolicy
import org.jetbrains.ifed.common.types.Requirements
import org.jetbrains.ifed.driver.api.http.FederatedTaskResult
import org.jetbrains.ifed.driver.api.temporal.FederatedIterationWorkflow
import org.jetbrains.ifed.driver.api.temporal.FederatedTaskWorkflow
import org.jetbrains.ifed.driver.api.temporal.IterationErrorSignal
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
 * Integration tests for [FederatedIterationWorkflowImpl] error-reporting:
 *   - reportError signal → computeStats() → signalParentErrorStats()
 *   - top-20 message aggregation and stable tie-break
 *   - 1000-report cap
 *   - Multiple-agent batch aggregation
 *
 * The parent [FederatedTaskWorkflow] is provided as an anonymous-object implementation
 * registered in the same test worker, following the pattern already used in
 * [FederatedTaskWorkflowTest]. We capture `reportIterationErrors` via mockk to assert
 * the forwarded [IterationErrorStats].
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
        message: String = "connection refused",
        taskId: String = "task-err",
        iterationId: String = "iter-01",
    ) = AgentErrorReport(
        agentId = agentId,
        taskId = taskId,
        iterationId = iterationId,
        iterationNumber = 1L,
        population = "test/pop",
        phase = phase,
        message = message,
        timestamp = System.currentTimeMillis(),
    )

    // ---- Test 1: single report propagates to parent ------------------------

    /**
     * Start a [FederatedTaskWorkflowImpl] (which spawns a [FederatedIterationWorkflowImpl]
     * as a child). Send one `reportError` signal carrying 1 entry. Assert that the
     * parent's `reportIterationErrors` was called with `totalReports == 1`.
     *
     * The parent here is [FederatedTaskWorkflowImpl] (real impl); we query its state via
     * `getErrorStats()` once the signal has been processed.
     */
    @Test
    fun `single report propagates to parent via getErrorStats`(
        testEnv: TestWorkflowEnvironment,
        worker: io.temporal.worker.Worker,
        workflow: FederatedTaskWorkflow,
    ) = runTest {
        val execWorker = testEnv.newWorker(EXECUTION_TASK_QUEUE)
        execWorker.registerActivitiesImplementations(executorMock)
        testEnv.start()

        val task = makeTask()
        WorkflowClient.execute<FederatedTaskResult> { workflow.execute(task) }

        // Wait for the iteration child to reach FEDERATE (proposalQueue wait)
        testEnv.sleep(Duration.ofSeconds(2))

        // Locate the child iteration workflow and send a reportError signal
        val childStub = findIterationWorkflow(testEnv)
        val report = makeReport(agentId = "agent-a")
        childStub.reportError(IterationErrorSignal(listOf(report)))

        // Allow signal processing
        testEnv.sleep(Duration.ofSeconds(1))

        val stats = workflow.getErrorStats()
        assertEquals(1, stats.totalReports)
        assertEquals(1, stats.totalFailedAgents)
        assertTrue(stats.countsByPhase.containsKey(ErrorPhase.FEDERATE))
    }

    // ---- Test 2: batch aggregated correctly --------------------------------

    /**
     * Send one `reportError` signal with 5 entries (3 PROPOSE, 2 SUBMIT from 3 distinct
     * agents). Assert the forwarded [IterationErrorStats] has correct `countsByPhase`,
     * `distinctFailedAgents == 3`, and `distinctAgentIds` sorted.
     */
    @Test
    fun `batch of reports aggregated with correct phase counts and distinct agents`(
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
            makeReport(agentId = "agent-a", phase = ErrorPhase.PROPOSE, message = "proposal failed"),
            makeReport(agentId = "agent-b", phase = ErrorPhase.PROPOSE, message = "proposal failed"),
            makeReport(agentId = "agent-c", phase = ErrorPhase.PROPOSE, message = "proposal failed"),
            makeReport(agentId = "agent-a", phase = ErrorPhase.SUBMIT, message = "submit error"),
            makeReport(agentId = "agent-b", phase = ErrorPhase.SUBMIT, message = "submit error"),
        )
        childStub.reportError(IterationErrorSignal(entries))
        testEnv.sleep(Duration.ofSeconds(1))

        val stats = workflow.getErrorStats()
        assertEquals(5, stats.totalReports)
        assertEquals(3, stats.totalFailedAgents)

        // Verify countsByPhase values per iteration; task stats aggregate via perIteration
        val iterStats = stats.perIteration.firstOrNull()
        checkNotNull(iterStats) { "Expected perIteration to be non-empty" }
        assertEquals(3, iterStats.countsByPhase[ErrorPhase.PROPOSE])
        assertEquals(2, iterStats.countsByPhase[ErrorPhase.SUBMIT])
        assertEquals(listOf("agent-a", "agent-b", "agent-c"), iterStats.distinctAgentIds)
    }

    // ---- Test 3: top-20 truncation + stable tie-break ----------------------

    /**
     * Enqueue 30 distinct messages with equal occurrence count (1 each). The top-20
     * list must contain exactly 20 entries. Because counts are tied, the secondary
     * sort key (message ascending) is used — so the alphabetically first 20 messages
     * must appear.
     */
    @Test
    fun `top-20 truncation with stable alphabetical tie-break`(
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
        // 30 distinct messages from distinct agents; all count=1
        val entries = (1..30).map { i ->
            // Pad with leading zeros so lexicographic order == numeric order
            makeReport(agentId = "agent-${i.toString().padStart(3, '0')}", message = "message-${i.toString().padStart(3, '0')}")
        }
        childStub.reportError(IterationErrorSignal(entries))
        testEnv.sleep(Duration.ofSeconds(1))

        val stats = workflow.getErrorStats()
        val iterStats = stats.perIteration.firstOrNull()
        checkNotNull(iterStats) { "Expected perIteration entry" }

        assertEquals(20, iterStats.topMessages.size)
        // The 20 messages with lowest message string come first (all count=1 → alphabetical)
        val topMsgs = iterStats.topMessages.map { it.message }
        assertEquals("message-001", topMsgs.first())
        assertEquals("message-020", topMsgs.last())
        // message-021 through message-030 must NOT appear
        assertTrue(topMsgs.none { it >= "message-021" }) {
            "Expected only the first 20 alphabetically but got: $topMsgs"
        }
        // Verify stable across a second run: ordering must be deterministic
        val statsAgain = workflow.getErrorStats()
        assertEquals(
            iterStats.topMessages.map { it.message },
            statsAgain.perIteration.first().topMessages.map { it.message }
        )
    }

    // ---- Test 4: cap at 1000 raw reports -----------------------------------

    /**
     * Send 1500 reports across multiple `reportError` signals (batched to avoid
     * Temporal event-size limits). Assert that the workflow does not crash and the
     * resulting [IterationErrorStats.totalReports] is capped at 1000.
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

        // Send in batches of 100 (15 × 100 = 1500 total)
        for (batch in 1..15) {
            val entries = (1..100).map { i ->
                makeReport(
                    agentId = "agent-${batch}-${i}",
                    message = "error-${batch}-${i}",
                )
            }
            childStub.reportError(IterationErrorSignal(entries))
        }
        testEnv.sleep(Duration.ofSeconds(2))

        // Must not crash; totalReports is capped at 1000
        val stats = workflow.getErrorStats()
        val iterStats = stats.perIteration.firstOrNull()
        checkNotNull(iterStats) { "Expected perIteration entry after 1500 reports" }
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
