package org.jetbrains.ifed.driver.core

import io.temporal.client.WorkflowClient
import io.temporal.testing.TestWorkflowEnvironment
import io.temporal.testing.TestWorkflowExtension
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.assigner.api.http.AgentProposal
import org.jetbrains.ifed.assigner.api.http.AgentProposalUpload
import org.jetbrains.ifed.assigner.api.http.AgentSubmission
import org.jetbrains.ifed.assigner.api.http.AgentTask
import org.jetbrains.ifed.assigner.api.http.ErrorPhase
import org.jetbrains.ifed.assigner.api.http.IterationErrorStats
import org.jetbrains.ifed.assigner.api.http.MessageCount
import org.jetbrains.ifed.common.types.AssignSeparationPolicy
import org.jetbrains.ifed.common.types.ComputationPolicy
import org.jetbrains.ifed.common.types.Requirements
import org.jetbrains.ifed.driver.api.http.FederatedIterationResult
import org.jetbrains.ifed.driver.api.http.FederatedTaskResult
import org.jetbrains.ifed.driver.api.temporal.FederatedIterationWorkflow
import org.jetbrains.ifed.driver.api.temporal.FederatedTaskWorkflow
import org.jetbrains.ifed.driver.api.temporal.IterationErrorSignal
import org.jetbrains.ifed.driver.api.temporal.WorkflowComputation
import org.jetbrains.ifed.driver.api.temporal.WorkflowIteration
import org.jetbrains.ifed.driver.api.temporal.WorkflowTask
import org.jetbrains.ifed.engine.api.common.ComputationEngine
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.population.Population
import org.jetbrains.ifed.population.VersionRange
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import java.nio.file.Path
import java.time.Duration

/**
 * Integration tests for [FederatedTaskWorkflowImpl] error-aggregation logic
 * exercised through the [FederatedTaskWorkflow.reportIterationErrors] signal and
 * [FederatedTaskWorkflow.getErrorStats] query.
 *
 * The child [FederatedIterationWorkflow] is replaced by a controllable anonymous-object
 * implementation that signals the parent with pre-crafted [IterationErrorStats] before
 * completing normally. This lets us drive the parent's aggregation logic without
 * spinning up the full execution pipeline.
 */
class FederatedTaskWorkflowErrorReportingTest {

    @RegisterExtension
    val testWorkflowExtension: TestWorkflowExtension = TestWorkflowExtension.newBuilder()
        .registerWorkflowImplementationTypes(FederatedTaskWorkflowImpl::class.java)
        .setDoNotStart(true)
        .build()

    // ---- fixtures ----------------------------------------------------------

    private fun makeTask(iterationCount: Long = 1L) = WorkflowTask(
        population = Population(
            name = "test/pop",
            cardinality = 0,
            version = VersionRange.of("1.0.0"),
        ),
        engine = ComputationEngine(type = ExecutionEngineType.TFF),
        workDir = "/tmp/federated",
        serverPlan = ArtifactReference("", ""),
        agentPlan = ArtifactReference("agent_plan.pb", "checksum"),
        sourceState = ArtifactReference("src", ""),
        policy = ComputationPolicy(emptyList(), AssignSeparationPolicy(0), Requirements()),
        iterationCount = iterationCount,
        storage = ArtifactStorageSpec.Fs(rootDir = Path.of("")),
        accessTtl = Duration.ofMinutes(10),
    )

    private fun makeIterationStats(
        iteration: Long,
        totalReports: Int = 3,
        distinctAgentIds: List<String> = listOf("agent-a", "agent-b"),
        countsByPhase: Map<ErrorPhase, Int> = mapOf(ErrorPhase.FEDERATE to totalReports),
        topMessages: List<MessageCount> = listOf(
            MessageCount("connection refused", ErrorPhase.FEDERATE, totalReports)
        ),
    ) = IterationErrorStats(
        iteration = iteration,
        totalReports = totalReports,
        distinctFailedAgents = distinctAgentIds.size,
        countsByPhase = countsByPhase,
        topMessages = topMessages,
        distinctAgentIds = distinctAgentIds,
    )

    /**
     * Registers an iteration workflow factory that immediately signals the parent with
     * the given [stats] list (one per iteration, matched by [WorkflowIteration.iterationNumber])
     * and completes.
     */
    private fun registerIterationSender(
        worker: io.temporal.worker.Worker,
        statsByIteration: Map<Long, IterationErrorStats>,
    ) {
        worker.registerWorkflowImplementationFactory(
            FederatedIterationWorkflow::class.java
        ) {
            object : FederatedIterationWorkflow {
                override fun execute(iteration: WorkflowIteration): FederatedIterationResult {
                    val stats = statsByIteration[iteration.iterationNumber]
                    if (stats != null) {
                        val parentId = io.temporal.workflow.Workflow.getInfo()
                            .parentWorkflowId.orElse(null)
                        if (parentId != null) {
                            val parent = io.temporal.workflow.Workflow.newExternalWorkflowStub(
                                FederatedTaskWorkflow::class.java, parentId
                            )
                            parent.reportIterationErrors(stats)
                        }
                    }
                    return FederatedIterationResult(ArtifactReference(iteration.targetState, "chk"))
                }

                override fun propose(proposal: AgentProposal) {}
                override fun submit(submission: AgentSubmission) {}
                override fun reportError(signal: IterationErrorSignal) {}
                override fun agentTask(): AgentTask = error("not used")
                override fun getApproval(agentId: String): AgentProposalUpload = error("not used")
            }
        }
    }

    // ---- Test 1: single iteration errors surface via getErrorStats ---------

    /**
     * A single [reportIterationErrors] signal for iteration 1 must be visible
     * via [FederatedTaskWorkflow.getErrorStats] with correct rollup values.
     */
    @Test
    fun `single iteration errors surface via getErrorStats query`(
        testEnv: TestWorkflowEnvironment,
        worker: io.temporal.worker.Worker,
        workflow: FederatedTaskWorkflow,
    ) = runTest {
        val iterationStats = makeIterationStats(
            iteration = 1L,
            totalReports = 5,
            distinctAgentIds = listOf("agent-a", "agent-b", "agent-c"),
            countsByPhase = mapOf(ErrorPhase.FEDERATE to 3, ErrorPhase.PROPOSE to 2),
            topMessages = listOf(
                MessageCount("connection refused", ErrorPhase.FEDERATE, 3),
                MessageCount("proposal timeout", ErrorPhase.PROPOSE, 2),
            ),
        )
        registerIterationSender(worker, mapOf(1L to iterationStats))
        testEnv.start()

        workflow.execute(makeTask(iterationCount = 1L))

        val stats = workflow.getErrorStats()
        assertEquals(5, stats.totalReports)
        assertEquals(3, stats.totalFailedAgents)
        assertEquals(3, stats.countsByPhase[ErrorPhase.FEDERATE])
        assertEquals(2, stats.countsByPhase[ErrorPhase.PROPOSE])
        assertEquals(2, stats.topMessages.size)
    }

    // ---- Test 2: multiple iterations union agent-ids -----------------------

    /**
     * Two [reportIterationErrors] signals from different iterations with overlapping
     * [distinctAgentIds] must yield [TaskErrorStats.totalFailedAgents] equal to the
     * union size, not the sum.
     */
    @Test
    fun `multiple iterations union agent-ids rather than summing`(
        testEnv: TestWorkflowEnvironment,
        worker: io.temporal.worker.Worker,
        workflow: FederatedTaskWorkflow,
    ) = runTest {
        // iteration 1: agents A, B
        // iteration 2: agents B, C  (agent-b appears in both)
        // union = {A, B, C} = 3 (sum would be 4)
        val stats1 = makeIterationStats(
            iteration = 1L,
            totalReports = 2,
            distinctAgentIds = listOf("agent-a", "agent-b"),
        )
        val stats2 = makeIterationStats(
            iteration = 2L,
            totalReports = 2,
            distinctAgentIds = listOf("agent-b", "agent-c"),
        )
        registerIterationSender(worker, mapOf(1L to stats1, 2L to stats2))
        testEnv.start()

        workflow.execute(makeTask(iterationCount = 2L))

        val stats = workflow.getErrorStats()
        assertEquals(4, stats.totalReports)
        assertEquals(3, stats.totalFailedAgents) {
            "Expected union of distinct agent ids (3) but got ${stats.totalFailedAgents}"
        }
    }

    // ---- Test 3: top messages merge across iterations ----------------------

    /**
     * Two iterations each with their own top-message lists; the task-level
     * [TaskErrorStats.topMessages] must sum per-(message, phase) counts across
     * iterations and return the top 20 overall (sorted by descending count, then
     * message asc).
     */
    @Test
    fun `top messages are merged and summed across iterations`(
        testEnv: TestWorkflowEnvironment,
        worker: io.temporal.worker.Worker,
        workflow: FederatedTaskWorkflow,
    ) = runTest {
        val stats1 = makeIterationStats(
            iteration = 1L,
            totalReports = 5,
            distinctAgentIds = listOf("agent-a"),
            topMessages = listOf(
                MessageCount("connection refused", ErrorPhase.FEDERATE, 3),
                MessageCount("timeout", ErrorPhase.PROPOSE, 2),
            ),
        )
        val stats2 = makeIterationStats(
            iteration = 2L,
            totalReports = 4,
            distinctAgentIds = listOf("agent-b"),
            topMessages = listOf(
                MessageCount("connection refused", ErrorPhase.FEDERATE, 4), // same message
                MessageCount("out of memory", ErrorPhase.SUBMIT, 1),
            ),
        )
        registerIterationSender(worker, mapOf(1L to stats1, 2L to stats2))
        testEnv.start()

        workflow.execute(makeTask(iterationCount = 2L))

        val stats = workflow.getErrorStats()
        // "connection refused / FEDERATE" appears in both iterations: 3 + 4 = 7
        val top = stats.topMessages
        val connEntry = top.find { it.message == "connection refused" && it.phase == ErrorPhase.FEDERATE }
        checkNotNull(connEntry) { "Expected 'connection refused' in topMessages" }
        assertEquals(7, connEntry.count)

        // Sorted by count desc → "connection refused" must be first
        assertEquals("connection refused", top.first().message)
    }

    // ---- Test 4: counts by phase aggregate across iterations ---------------

    /**
     * [TaskErrorStats.countsByPhase] must be the per-phase sum over all iterations.
     */
    @Test
    fun `countsByPhase aggregates across iterations`(
        testEnv: TestWorkflowEnvironment,
        worker: io.temporal.worker.Worker,
        workflow: FederatedTaskWorkflow,
    ) = runTest {
        val stats1 = makeIterationStats(
            iteration = 1L,
            totalReports = 5,
            distinctAgentIds = listOf("agent-a"),
            countsByPhase = mapOf(ErrorPhase.FEDERATE to 3, ErrorPhase.PROPOSE to 2),
            topMessages = listOf(MessageCount("err", ErrorPhase.FEDERATE, 3)),
        )
        val stats2 = makeIterationStats(
            iteration = 2L,
            totalReports = 4,
            distinctAgentIds = listOf("agent-b"),
            countsByPhase = mapOf(ErrorPhase.FEDERATE to 2, ErrorPhase.SUBMIT to 2),
            topMessages = listOf(MessageCount("err", ErrorPhase.FEDERATE, 2)),
        )
        registerIterationSender(worker, mapOf(1L to stats1, 2L to stats2))
        testEnv.start()

        workflow.execute(makeTask(iterationCount = 2L))

        val stats = workflow.getErrorStats()
        assertEquals(5, stats.countsByPhase[ErrorPhase.FEDERATE]) {
            "FEDERATE: expected 3+2=5 but got ${stats.countsByPhase[ErrorPhase.FEDERATE]}"
        }
        assertEquals(2, stats.countsByPhase[ErrorPhase.PROPOSE]) {
            "PROPOSE: expected 2 but got ${stats.countsByPhase[ErrorPhase.PROPOSE]}"
        }
        assertEquals(2, stats.countsByPhase[ErrorPhase.SUBMIT]) {
            "SUBMIT: expected 2 but got ${stats.countsByPhase[ErrorPhase.SUBMIT]}"
        }
        // Phases with zero count must NOT appear
        assertTrue(
            stats.countsByPhase[ErrorPhase.UPLOAD] == null ||
                stats.countsByPhase[ErrorPhase.UPLOAD] == 0
        ) {
            "Unexpected UPLOAD phase entry: ${stats.countsByPhase[ErrorPhase.UPLOAD]}"
        }
    }

    // ---- Test 5: totalReports sums across iterations -----------------------

    /**
     * [TaskErrorStats.totalReports] must equal the sum of per-iteration totalReports.
     */
    @Test
    fun `totalReports sums across iterations`(
        testEnv: TestWorkflowEnvironment,
        worker: io.temporal.worker.Worker,
        workflow: FederatedTaskWorkflow,
    ) = runTest {
        val stats1 = makeIterationStats(iteration = 1L, totalReports = 7)
        val stats2 = makeIterationStats(iteration = 2L, totalReports = 11)
        registerIterationSender(worker, mapOf(1L to stats1, 2L to stats2))
        testEnv.start()

        workflow.execute(makeTask(iterationCount = 2L))

        val stats = workflow.getErrorStats()
        assertEquals(18, stats.totalReports)
    }

    // ---- Test 6: no errors returns zeroed stats ----------------------------

    /**
     * When no [reportIterationErrors] signals are sent the [getErrorStats] query must
     * return a [TaskErrorStats] with all-zero / empty collections.
     */
    @Test
    fun `no errors returns empty stats`(
        testEnv: TestWorkflowEnvironment,
        worker: io.temporal.worker.Worker,
        workflow: FederatedTaskWorkflow,
    ) = runTest {
        registerIterationSender(worker, emptyMap())
        testEnv.start()

        workflow.execute(makeTask(iterationCount = 1L))

        val stats = workflow.getErrorStats()
        assertEquals(0, stats.totalReports)
        assertEquals(0, stats.totalFailedAgents)
        assertTrue(stats.countsByPhase.isEmpty() || stats.countsByPhase.values.all { it == 0 })
        assertTrue(stats.topMessages.isEmpty())
    }

    // ---- Test 7: perIteration list sorted by iteration number --------------

    /**
     * [TaskErrorStats.perIteration] must be sorted by iteration number ascending,
     * regardless of the order in which signals are received.
     */
    @Test
    fun `perIteration list is sorted by iteration number`(
        testEnv: TestWorkflowEnvironment,
        worker: io.temporal.worker.Worker,
        workflow: FederatedTaskWorkflow,
    ) = runTest {
        val stats1 = makeIterationStats(iteration = 1L)
        val stats2 = makeIterationStats(iteration = 2L)
        // Send in normal order; but the map may iterate in any order
        registerIterationSender(worker, mapOf(2L to stats2, 1L to stats1))
        testEnv.start()

        workflow.execute(makeTask(iterationCount = 2L))

        val perIteration = workflow.getErrorStats().perIteration
        assertEquals(2, perIteration.size)
        assertEquals(1L, perIteration[0].iteration)
        assertEquals(2L, perIteration[1].iteration)
    }

    // ---- Test 8: task-level top-20 cap -------------------------------------

    /**
     * Even when the union of per-iteration topMessages lists exceeds 20 entries,
     * [TaskErrorStats.topMessages] must be capped at 20.
     */
    @Test
    fun `task-level topMessages capped at 20`(
        testEnv: TestWorkflowEnvironment,
        worker: io.temporal.worker.Worker,
        workflow: FederatedTaskWorkflow,
    ) = runTest {
        // Create two iterations each contributing 15 distinct messages → 30 entries after merge
        val messages1 = (1..15).map { MessageCount("msg-A-$it", ErrorPhase.FEDERATE, it) }
        val messages2 = (1..15).map { MessageCount("msg-B-$it", ErrorPhase.FEDERATE, it) }

        val stats1 = IterationErrorStats(
            iteration = 1L,
            totalReports = 15,
            distinctFailedAgents = 1,
            countsByPhase = mapOf(ErrorPhase.FEDERATE to 15),
            topMessages = messages1,
            distinctAgentIds = listOf("agent-a"),
        )
        val stats2 = IterationErrorStats(
            iteration = 2L,
            totalReports = 15,
            distinctFailedAgents = 1,
            countsByPhase = mapOf(ErrorPhase.FEDERATE to 15),
            topMessages = messages2,
            distinctAgentIds = listOf("agent-b"),
        )
        registerIterationSender(worker, mapOf(1L to stats1, 2L to stats2))
        testEnv.start()

        workflow.execute(makeTask(iterationCount = 2L))

        val stats = workflow.getErrorStats()
        assertTrue(stats.topMessages.size <= 20) {
            "Expected at most 20 task-level top messages but got ${stats.topMessages.size}"
        }
    }
}
