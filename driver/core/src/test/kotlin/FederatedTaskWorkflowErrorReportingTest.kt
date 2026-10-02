package org.jetbrains.ifed.driver.core

import io.temporal.client.WorkflowClient
import io.temporal.testing.TestWorkflowEnvironment
import io.temporal.testing.TestWorkflowExtension
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.engine.api.common.*
import org.jetbrains.ifed.assigner.api.http.FailureCount
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.assigner.api.http.AgentProposal
import org.jetbrains.ifed.assigner.api.http.AgentProposalUpload
import org.jetbrains.ifed.assigner.api.http.AgentSubmission
import org.jetbrains.ifed.assigner.api.http.AgentTask
import org.jetbrains.ifed.assigner.api.http.ErrorCategory
import org.jetbrains.ifed.assigner.api.http.ErrorPhase
import org.jetbrains.ifed.assigner.api.http.IterationErrorStats
import org.jetbrains.ifed.common.types.AssignSeparationPolicy
import org.jetbrains.ifed.common.types.ComputationPolicy
import org.jetbrains.ifed.common.types.Requirements
import org.jetbrains.ifed.driver.api.http.FederatedIterationResult
import org.jetbrains.ifed.driver.api.http.FederatedTaskResult
import org.jetbrains.ifed.driver.api.temporal.FederatedIterationWorkflow
import org.jetbrains.ifed.driver.api.temporal.FederatedTaskWorkflow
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
 * exercised through the [FederatedTaskWorkflow.reportIterationAborts] signal and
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
        engine = ComputationEngine(type = ExecutionEngineType.KOTLIN),
        workDir = "/tmp/federated",
        serverPlan = ArtifactReference("", ""),
        agentPlan = ArtifactReference("agent_plan.pb", "checksum"),
        sourceState = ArtifactReference("src", ""),
        policy = ComputationPolicy(emptyList(), AssignSeparationPolicy(0), Requirements()),
        iterationCount = iterationCount,
        storage = ArtifactStorageSpec.Fs(rootDir = Path.of("")),
        accessTtl = Duration.ofMinutes(10),
        metrics = null,
    )

    private fun makeIterationStats(
        iteration: Long,
        totalReports: Int = 3,
        distinctAgentIds: List<String> = listOf("agent-a", "agent-b"),
        countsByPhase: Map<ErrorPhase, Int> = mapOf(ErrorPhase.FEDERATE to totalReports),
        countsByCategory: Map<ErrorCategory, Int> = mapOf(ErrorCategory.NETWORK to totalReports),
    ) = IterationErrorStats(
        iteration = iteration,
        totalReports = totalReports,
        distinctFailedAgents = distinctAgentIds.size,
        countsByPhase = countsByPhase,
        countsByCategory = countsByCategory,
        distinctAgentIds = distinctAgentIds,
        diagnostics = listOf(FailureCount(FailureReason.WORKER_EXIT_UNKNOWN, ExecutionStage.TRAINING, totalReports)),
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
                            parent.reportIterationAborts(stats)
                        }
                    }
                    return FederatedIterationResult(ArtifactReference(iteration.targetState, "chk"))
                }

                override fun propose(proposal: AgentProposal) {}
                override fun submit(submission: AgentSubmission) {}
                override fun abort(abort: org.jetbrains.ifed.assigner.api.http.AgentAbort) {}
                override fun agentTask(): AgentTask = error("not used")
                override fun getApproval(agentId: String): AgentProposalUpload = error("not used")
                override fun getAbortStats(): IterationErrorStats = error("not used")
            }
        }
    }

    // ---- Test 1: single iteration errors surface via getErrorStats ---------

    /**
     * A single [reportIterationAborts] signal for iteration 1 must be visible
     * via [FederatedTaskWorkflow.getErrorStats] with correct rollup values.
     */
    @Test
    fun `transfer retry evidence survives Temporal signals and task aggregation`(
        testEnv: TestWorkflowEnvironment,
        worker: io.temporal.worker.Worker,
        workflow: FederatedTaskWorkflow,
    ) = runTest {
        val diagnostic = FailureCount.report(FailureReason.ARTIFACT_STORAGE_UNAVAILABLE,
            ExecutionStage.INPUT_STATE_DOWNLOAD, FailureContext(null, emptyList(), true))
        val iterations = (1L..2L).associateWith { iteration ->
            makeIterationStats(iteration, totalReports = 1, countsByPhase = mapOf(ErrorPhase.DOWNLOAD to 1))
                .copy(diagnostics = listOf(diagnostic))
        }
        registerIterationSender(worker, iterations)
        testEnv.start()
        workflow.execute(makeTask(iterationCount = 2))
        val stats = workflow.getErrorStats()
        assertEquals(2, stats.countsByPhase[ErrorPhase.DOWNLOAD])
        assertEquals(listOf(diagnostic.copy(count = 2, otherCount = 2)), stats.diagnostics)
        assertTrue(stats.perIteration.all { it.diagnostics!!.single().retriesExhausted == true })
    }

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
            countsByCategory = mapOf(ErrorCategory.NETWORK to 3, ErrorCategory.TIMEOUT to 2),
        )
        registerIterationSender(worker, mapOf(1L to iterationStats))
        testEnv.start()

        workflow.execute(makeTask(iterationCount = 1L))

        val stats = workflow.getErrorStats()
        assertEquals(5, stats.totalReports)
        assertEquals(3, stats.totalFailedAgents)
        assertEquals(3, stats.countsByPhase[ErrorPhase.FEDERATE])
        assertEquals(2, stats.countsByPhase[ErrorPhase.PROPOSE])
        assertEquals(3, stats.countsByCategory[ErrorCategory.NETWORK])
        assertEquals(2, stats.countsByCategory[ErrorCategory.TIMEOUT])
    }

    // ---- Test 2: multiple iterations union agent-ids -----------------------

    /**
     * Two [reportIterationAborts] signals from different iterations with overlapping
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
        assertEquals(listOf(FailureCount(FailureReason.WORKER_EXIT_UNKNOWN, ExecutionStage.TRAINING, 4)), stats.diagnostics)
        assertEquals(4, stats.totalReports)
        assertEquals(3, stats.totalFailedAgents) {
            "Expected union of distinct agent ids (3) but got ${stats.totalFailedAgents}"
        }
    }

    // ---- Test 3: categories merge across iterations ------------------------

    /**
     * Two iterations each with their own category counts; the task-level
     * [TaskErrorStats.countsByCategory] must sum per-category counts across iterations.
     */
    @Test
    fun `countsByCategory are merged and summed across iterations`(
        testEnv: TestWorkflowEnvironment,
        worker: io.temporal.worker.Worker,
        workflow: FederatedTaskWorkflow,
    ) = runTest {
        val stats1 = makeIterationStats(
            iteration = 1L,
            totalReports = 5,
            distinctAgentIds = listOf("agent-a"),
            countsByPhase = mapOf(ErrorPhase.FEDERATE to 5),
            countsByCategory = mapOf(ErrorCategory.NETWORK to 3, ErrorCategory.TIMEOUT to 2),
        )
        val stats2 = makeIterationStats(
            iteration = 2L,
            totalReports = 4,
            distinctAgentIds = listOf("agent-b"),
            countsByPhase = mapOf(ErrorPhase.FEDERATE to 4),
            countsByCategory = mapOf(ErrorCategory.NETWORK to 4, ErrorCategory.OUT_OF_MEMORY to 1),
        )
        registerIterationSender(worker, mapOf(1L to stats1, 2L to stats2))
        testEnv.start()

        workflow.execute(makeTask(iterationCount = 2L))

        val stats = workflow.getErrorStats()
        // NETWORK should sum across iterations: 3 + 4 = 7
        assertEquals(7, stats.countsByCategory[ErrorCategory.NETWORK])
        assertEquals(2, stats.countsByCategory[ErrorCategory.TIMEOUT])
        assertEquals(1, stats.countsByCategory[ErrorCategory.OUT_OF_MEMORY])
        // CHECKSUM_FAILED never appeared → absent
        assertTrue(ErrorCategory.CHECKSUM_FAILED !in stats.countsByCategory)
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
            countsByCategory = mapOf(ErrorCategory.NETWORK to 5),
        )
        val stats2 = makeIterationStats(
            iteration = 2L,
            totalReports = 4,
            distinctAgentIds = listOf("agent-b"),
            countsByPhase = mapOf(ErrorPhase.FEDERATE to 2, ErrorPhase.SUBMIT to 2),
            countsByCategory = mapOf(ErrorCategory.NETWORK to 4),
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
     * When no [reportIterationAborts] signals are sent the [getErrorStats] query must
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
        assertTrue(stats.countsByCategory.isEmpty() || stats.countsByCategory.values.all { it == 0 })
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
}
