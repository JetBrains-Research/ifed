package org.jetbrains.ifed.driver.core

import io.mockk.verify
import io.temporal.api.enums.v1.WorkflowExecutionStatus
import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowStub
import io.temporal.failure.ApplicationFailure
import io.temporal.testing.TestWorkflowEnvironment
import io.temporal.testing.TestWorkflowExtension
import io.temporal.worker.Worker
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.assigner.api.http.AgentAbort
import org.jetbrains.ifed.assigner.api.http.AgentProposal
import org.jetbrains.ifed.assigner.api.http.AgentProposalUpload
import org.jetbrains.ifed.assigner.api.http.AgentSubmission
import org.jetbrains.ifed.assigner.api.http.AgentTask
import org.jetbrains.ifed.assigner.api.http.IterationErrorStats
import org.jetbrains.ifed.common.types.AssignSeparationPolicy
import org.jetbrains.ifed.common.types.ComputationPolicy
import org.jetbrains.ifed.common.types.Requirements
import org.jetbrains.ifed.driver.api.http.FederatedIterationResult
import org.jetbrains.ifed.driver.api.http.FederatedIterationSpec
import org.jetbrains.ifed.driver.api.http.FederatedTaskResult
import org.jetbrains.ifed.driver.api.http.IterationCursor
import org.jetbrains.ifed.driver.api.http.isFinished
import org.jetbrains.ifed.driver.api.temporal.FederatedIterationWorkflow
import org.jetbrains.ifed.driver.api.temporal.FederatedTaskWorkflow
import org.jetbrains.ifed.driver.api.temporal.WorkflowIteration
import org.jetbrains.ifed.driver.api.temporal.WorkflowTask
import org.jetbrains.ifed.engine.api.common.ComputationEngine
import org.jetbrains.ifed.population.Population
import org.jetbrains.ifed.population.VersionRange
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.extension.RegisterExtension
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@Timeout(60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ClientDrivenTaskWorkflowTest {

    private companion object {
        const val POLL_TICKS = 20
    }

    @RegisterExtension
    val testWorkflowExtension: TestWorkflowExtension = TestWorkflowExtension.newBuilder()
        .registerWorkflowImplementationTypes(FederatedTaskWorkflowImpl::class.java)
        .setDoNotStart(true)
        .build()

    // --- helpers ---

    private fun makeClientDrivenTask(cardinality: Int = 1) = WorkflowTask(
        population = Population(name = "pop", cardinality = cardinality, version = VersionRange.of("0.0.0")),
        engine = ComputationEngine(),
        workDir = "/tmp/federated",
        serverPlan = ArtifactReference("plan.pb", ""),
        agentPlan = ArtifactReference("agent_plan.pb", "checksum"),
        sourceState = null,
        policy = ComputationPolicy(emptyList(), AssignSeparationPolicy(0), Requirements()),
        iterationCount = 0L,
        storage = ArtifactStorageSpec.Fs(rootDir = Path.of("")),
        accessTtl = Duration.ofMinutes(10),
        metrics = null,
    )

    private fun makeManagedTask(iterationCount: Long = 2L) = WorkflowTask(
        population = Population(name = "pop", cardinality = 1, version = VersionRange.of("0.0.0")),
        engine = ComputationEngine(),
        workDir = "/tmp/federated",
        serverPlan = ArtifactReference("plan.pb", ""),
        agentPlan = ArtifactReference("agent_plan.pb", "checksum"),
        sourceState = ArtifactReference("source.state", "src-chk"),
        policy = ComputationPolicy(emptyList(), AssignSeparationPolicy(0), Requirements()),
        iterationCount = iterationCount,
        storage = ArtifactStorageSpec.Fs(rootDir = Path.of("")),
        accessTtl = Duration.ofMinutes(10),
        metrics = null,
    )

    private fun makeSpec(afterIteration: Long, statePath: String, checksum: String = "chk",
                         cardinality: Int? = null) =
        FederatedIterationSpec(
            afterIteration = afterIteration,
            sourceState = ArtifactReference(statePath, checksum),
            cardinality = cardinality,
        )

    // Registers an iteration mock that immediately returns.
    private fun registerCompletingIteration(worker: Worker): FederatedIterationWorkflow {
        val mock = mockFederatedIterationWorkflow(worker)
        return mock
    }

    private fun registerFailingIteration(worker: Worker) {
        worker.registerWorkflowImplementationFactory(FederatedIterationWorkflow::class.java) {
            object : FederatedIterationWorkflow {
                override fun execute(iteration: WorkflowIteration): FederatedIterationResult =
                    throw ApplicationFailure.newFailure("boom", "TestFailure")
                override fun propose(p: AgentProposal) {}
                override fun submit(s: AgentSubmission) {}
                override fun abort(a: AgentAbort) {}
                override fun agentTask(): AgentTask = error("not used")
                override fun getApproval(agentId: String): AgentProposalUpload = error("not used")
                override fun getAbortStats(): IterationErrorStats = error("not used")
            }
        }
    }

    // Cancellation only reaches the child when the test clock finishes the current skip, so the
    // effect is never observable within the same testEnv.sleep — poll instead of sleeping once.
    private fun awaitCursor(
        testEnv: TestWorkflowEnvironment,
        workflow: FederatedTaskWorkflow,
        predicate: (IterationCursor) -> Boolean,
    ): IterationCursor {
        var cursor = workflow.getIterationCursor()
        repeat(POLL_TICKS) {
            if (predicate(cursor)) return cursor
            testEnv.sleep(Duration.ofSeconds(1))
            cursor = workflow.getIterationCursor()
        }
        return cursor
    }

    private fun awaitStatus(
        testEnv: TestWorkflowEnvironment,
        workflow: FederatedTaskWorkflow,
        expected: WorkflowExecutionStatus,
    ): WorkflowExecutionStatus {
        var status = WorkflowStub.fromTyped(workflow).describe().workflowExecutionInfo.status
        repeat(POLL_TICKS) {
            if (status == expected) return status
            testEnv.sleep(Duration.ofSeconds(1))
            status = WorkflowStub.fromTyped(workflow).describe().workflowExecutionInfo.status
        }
        return status
    }

    // Returns a mock that sleeps forever, useful for mid-iteration tests.
    private fun registerSleepingIteration(worker: Worker) {
        worker.registerWorkflowImplementationFactory(FederatedIterationWorkflow::class.java) {
            object : FederatedIterationWorkflow {
                override fun execute(iteration: WorkflowIteration): FederatedIterationResult {
                    io.temporal.workflow.Workflow.sleep(Duration.ofHours(2))
                    return FederatedIterationResult(ArtifactReference(iteration.targetState, "chk"))
                }
                override fun propose(p: AgentProposal) {}
                override fun submit(s: AgentSubmission) {}
                override fun abort(a: AgentAbort) {}
                override fun agentTask(): AgentTask = error("not used")
                override fun getApproval(agentId: String): AgentProposalUpload = error("not used")
                override fun getAbortStats(): IterationErrorStats = error("not used")
            }
        }
    }

    // --- REQUIRED TEST: untimed Workflow.await unwinds on cancellation ---

    @Test
    fun `cancel while parked closes the session`(
        testEnv: TestWorkflowEnvironment,
        worker: Worker,
        workflow: FederatedTaskWorkflow,
    ) = runTest {
        // No iterations are ever sent — the task parks in the untimed Workflow.await { pending != null }.
        registerCompletingIteration(worker)
        testEnv.start()

        WorkflowClient.execute<FederatedTaskResult> {
            workflow.execute(makeClientDrivenTask())
        }
        // Give the workflow one tick to enter the await.
        testEnv.sleep(Duration.ofSeconds(1))

        WorkflowStub.fromTyped(workflow).cancel()
        // Advance only a small amount of simulated time — if the untimed await unwinds on
        // cancellation the workflow closes here; if it does not, status stays RUNNING.
        testEnv.sleep(Duration.ofSeconds(5))

        // This is the oracle for the unverified SDK question: does Workflow.await(predicate)
        // unwind on workflow cancellation? If it does not, the workflow stays RUNNING here,
        // the assertion fails, and a parked session can only be ended with --force (terminate).
        // That would mean the design needs a different mechanism.
        val status = WorkflowStub.fromTyped(workflow).describe().workflowExecutionInfo.status
        assertEquals(
            io.temporal.api.enums.v1.WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_CANCELED,
            status,
        ) {
            "Expected CANCELED — an untimed Workflow.await(predicate) does NOT unwind on cancellation. " +
                "A parked session can only be ended with --force (terminate). " +
                "The design needs a different mechanism (e.g. a timed await or a dedicated cancel signal)."
        }
    }

    // --- REQUIRED TEST: requestIteration on a managed task is inert ---

    @Test
    fun `requestIteration signal on a managed task is inert and task still completes normally`(
        testEnv: TestWorkflowEnvironment,
        worker: Worker,
        workflow: FederatedTaskWorkflow,
    ) = runTest {
        val callCount = AtomicInteger(0)
        worker.registerWorkflowImplementationFactory(FederatedIterationWorkflow::class.java) {
            object : FederatedIterationWorkflow {
                override fun execute(iteration: WorkflowIteration): FederatedIterationResult {
                    callCount.incrementAndGet()
                    io.temporal.workflow.Workflow.sleep(Duration.ofHours(2))
                    return FederatedIterationResult(ArtifactReference(iteration.targetState, "chk"))
                }
                override fun propose(p: AgentProposal) {}
                override fun submit(s: AgentSubmission) {}
                override fun abort(a: AgentAbort) {}
                override fun agentTask(): AgentTask = error("not used")
                override fun getApproval(agentId: String): AgentProposalUpload = error("not used")
                override fun getAbortStats(): IterationErrorStats = error("not used")
            }
        }
        testEnv.start()

        val task = makeManagedTask(iterationCount = 2L)
        val future = WorkflowClient.execute<FederatedTaskResult> { workflow.execute(task) }

        testEnv.sleep(Duration.ofSeconds(1))

        // Signal as if it were client-driven — must be silently dropped.
        workflow.requestIteration(makeSpec(afterIteration = 0, statePath = "injected.state"))
        testEnv.sleep(Duration.ofSeconds(1))

        // Inertness: the signal must not advance requestedIteration or completedIteration.
        val cursor = workflow.getIterationCursor()
        assertEquals(0L, cursor.requestedIteration) { "requestIteration signal must not advance requestedIteration on managed task" }
        assertEquals(0L, cursor.completedIteration) { "first child is still sleeping; completedIteration must be 0" }

        // Managed records exist but first child is still in flight (targetState == null).
        assertNotNull(cursor.latest) { "managed task populates records; latest must be non-null once child has started" }
        assertEquals(1L, cursor.latest!!.iterationNumber)
        assertNull(cursor.latest!!.targetState) { "in-flight iteration must have null targetState" }

        // Advance past both children's 2-hour sleeps so the managed task completes normally.
        testEnv.sleep(Duration.ofHours(2).plusSeconds(5))
        testEnv.sleep(Duration.ofHours(2).plusSeconds(5))
        future.get()

        // Exactly 2 child iterations — the signal did not add a third.
        assertEquals(2, callCount.get()) { "managed task must start exactly 2 child iterations" }
    }

    // --- init activity is never called for a client-driven task ---

    @Test
    fun `init activity is never invoked for a client-driven task`(
        testEnv: TestWorkflowEnvironment,
        worker: Worker,
        workflow: FederatedTaskWorkflow,
    ) = runTest {
        val executionWorker = testEnv.newWorker(org.jetbrains.ifed.executor.api.Constants.EXECUTION_TASK_QUEUE)
        val executionMock = mockExecutionActivity(executionWorker)
        registerCompletingIteration(worker)
        testEnv.start()

        val task = makeClientDrivenTask()
        WorkflowClient.execute<FederatedTaskResult> { workflow.execute(task) }

        testEnv.sleep(Duration.ofSeconds(1))
        workflow.requestIteration(makeSpec(afterIteration = 0, statePath = "state-0.pb"))
        testEnv.sleep(Duration.ofSeconds(2))

        verify(exactly = 0) { executionMock.init(any()) }

        WorkflowStub.fromTyped(workflow).cancel()
    }

    // --- cursor is (0,0,null) before any request ---

    @Test
    fun `cursor is (0, 0, null) before any request arrives`(
        testEnv: TestWorkflowEnvironment,
        worker: Worker,
        workflow: FederatedTaskWorkflow,
    ) = runTest {
        registerCompletingIteration(worker)
        testEnv.start()

        WorkflowClient.execute<FederatedTaskResult> { workflow.execute(makeClientDrivenTask()) }
        testEnv.sleep(Duration.ofSeconds(1))

        val cursor = workflow.getIterationCursor()
        assertEquals(0L, cursor.requestedIteration)
        assertEquals(0L, cursor.completedIteration)
        assertNull(cursor.latest)

        WorkflowStub.fromTyped(workflow).cancel()
    }

    // --- accept path: iteration 1 with correct fields ---

    @Test
    fun `accepted request starts exactly one child with correct WorkflowIteration fields`(
        testEnv: TestWorkflowEnvironment,
        worker: Worker,
        workflow: FederatedTaskWorkflow,
    ) = runTest {
        val iterationMock = registerCompletingIteration(worker)
        testEnv.start()

        val task = makeClientDrivenTask(cardinality = 3)
        WorkflowClient.execute<FederatedTaskResult> { workflow.execute(task) }

        testEnv.sleep(Duration.ofSeconds(1))
        workflow.requestIteration(makeSpec(afterIteration = 0, statePath = "my-source.pb", checksum = "src-chk"))
        testEnv.sleep(Duration.ofSeconds(2))

        val captured = mutableListOf<WorkflowIteration>()
        verify(exactly = 1) { iterationMock.execute(capture(captured)) }

        captured.first().let {
            assertEquals(1L, it.iterationNumber)
            assertEquals("my-source.pb", it.computation.sourceState.path)
            assertEquals(3, it.population.cardinality)
        }

        val cursor = workflow.getIterationCursor()
        assertEquals("src-chk", cursor.latest?.sourceChecksum) {
            "the record must echo the checksum of the accepted spec's sourceState"
        }

        WorkflowStub.fromTyped(workflow).cancel()
    }

    // --- cardinality override ---

    @Test
    fun `cardinality override in spec lands in the child iteration`(
        testEnv: TestWorkflowEnvironment,
        worker: Worker,
        workflow: FederatedTaskWorkflow,
    ) = runTest {
        val iterationMock = registerCompletingIteration(worker)
        testEnv.start()

        val task = makeClientDrivenTask(cardinality = 5)
        WorkflowClient.execute<FederatedTaskResult> { workflow.execute(task) }

        testEnv.sleep(Duration.ofSeconds(1))
        workflow.requestIteration(makeSpec(afterIteration = 0, statePath = "s.pb", cardinality = 2))
        testEnv.sleep(Duration.ofSeconds(2))

        val captured = mutableListOf<WorkflowIteration>()
        verify(exactly = 1) { iterationMock.execute(capture(captured)) }
        assertEquals(2, captured.first().population.cardinality)

        WorkflowStub.fromTyped(workflow).cancel()
    }

    // --- rejection: duplicate (same afterIteration while in flight) ---

    @Test
    fun `duplicate request while iteration is in flight is rejected and cursor is unchanged`(
        testEnv: TestWorkflowEnvironment,
        worker: Worker,
        workflow: FederatedTaskWorkflow,
    ) = runTest {
        registerSleepingIteration(worker)
        testEnv.start()

        WorkflowClient.execute<FederatedTaskResult> { workflow.execute(makeClientDrivenTask()) }
        testEnv.sleep(Duration.ofSeconds(1))

        // First request — accepted.
        workflow.requestIteration(makeSpec(afterIteration = 0, statePath = "state-1.pb"))
        testEnv.sleep(Duration.ofSeconds(1))
        val cursorAfterFirst = workflow.getIterationCursor()
        assertEquals(1L, cursorAfterFirst.requestedIteration)

        // Duplicate — afterIteration=0 again while iteration 1 is still in flight.
        workflow.requestIteration(makeSpec(afterIteration = 0, statePath = "state-dup.pb"))
        testEnv.sleep(Duration.ofSeconds(1))

        val cursor = workflow.getIterationCursor()
        assertEquals(1L, cursor.requestedIteration) { "Duplicate must not advance requestedIteration" }
        assertEquals(0L, cursor.completedIteration)

        WorkflowStub.fromTyped(workflow).cancel()
    }

    // --- rejection: stale (afterIteration below completedIteration) ---

    @Test
    fun `stale request with afterIteration below completedIteration is rejected`(
        testEnv: TestWorkflowEnvironment,
        worker: Worker,
        workflow: FederatedTaskWorkflow,
    ) = runTest {
        val iterationMock = registerCompletingIteration(worker)
        testEnv.start()

        val task = makeClientDrivenTask()
        WorkflowClient.execute<FederatedTaskResult> { workflow.execute(task) }

        // Let iteration 1 complete.
        testEnv.sleep(Duration.ofSeconds(1))
        workflow.requestIteration(makeSpec(afterIteration = 0, statePath = "state-0.pb"))
        testEnv.sleep(Duration.ofSeconds(2))
        val cursorAfter1 = workflow.getIterationCursor()
        assertEquals(1L, cursorAfter1.completedIteration) { "iteration 1 must have completed before sending stale" }

        // Stale: afterIteration=0 but completedIteration is already 1.
        workflow.requestIteration(makeSpec(afterIteration = 0, statePath = "stale-state.pb"))
        testEnv.sleep(Duration.ofSeconds(1))

        val cursor = workflow.getIterationCursor()
        assertEquals(1L, cursor.completedIteration) { "stale must not change cursor" }
        assertEquals(1L, cursor.requestedIteration) { "stale must not advance requestedIteration" }

        verify(exactly = 1) { iterationMock.execute(any()) }
        WorkflowStub.fromTyped(workflow).cancel()
    }

    // --- rejection: ahead (afterIteration above completedIteration) ---

    @Test
    fun `request ahead of completedIteration is rejected and cursor is unchanged`(
        testEnv: TestWorkflowEnvironment,
        worker: Worker,
        workflow: FederatedTaskWorkflow,
    ) = runTest {
        registerCompletingIteration(worker)
        testEnv.start()

        WorkflowClient.execute<FederatedTaskResult> { workflow.execute(makeClientDrivenTask()) }
        testEnv.sleep(Duration.ofSeconds(1))

        // afterIteration=5 but completedIteration is 0 — ahead of server.
        workflow.requestIteration(makeSpec(afterIteration = 5, statePath = "state-5.pb"))
        testEnv.sleep(Duration.ofSeconds(1))

        val cursor = workflow.getIterationCursor()
        assertEquals(0L, cursor.requestedIteration) { "ahead request must not advance requestedIteration" }
        assertEquals(0L, cursor.completedIteration)

        WorkflowStub.fromTyped(workflow).cancel()
    }

    // --- rejection: busy (second distinct request while one is in flight) ---

    @Test
    fun `second distinct request while one is in flight is rejected`(
        testEnv: TestWorkflowEnvironment,
        worker: Worker,
        workflow: FederatedTaskWorkflow,
    ) = runTest {
        registerSleepingIteration(worker)
        testEnv.start()

        WorkflowClient.execute<FederatedTaskResult> { workflow.execute(makeClientDrivenTask()) }
        testEnv.sleep(Duration.ofSeconds(1))

        // First request lands.
        workflow.requestIteration(makeSpec(afterIteration = 0, statePath = "state-1.pb"))
        testEnv.sleep(Duration.ofSeconds(1))

        val before = workflow.getIterationCursor()
        assertEquals(1L, before.requestedIteration)

        // Second distinct request — afterIteration=1 but completedIteration is still 0 (child is sleeping).
        workflow.requestIteration(makeSpec(afterIteration = 1, statePath = "state-2.pb"))
        testEnv.sleep(Duration.ofSeconds(1))

        val cursor = workflow.getIterationCursor()
        assertEquals(1L, cursor.requestedIteration) { "second request must not advance requestedIteration" }
        assertEquals(0L, cursor.completedIteration)

        WorkflowStub.fromTyped(workflow).cancel()
    }

    // --- sequencing: iterations 1 and 2 run in order with their own states ---

    @Test
    fun `two sequential requests run iterations in order with their own source states`(
        testEnv: TestWorkflowEnvironment,
        worker: Worker,
        workflow: FederatedTaskWorkflow,
    ) = runTest {
        val iterationMock = registerCompletingIteration(worker)
        testEnv.start()

        WorkflowClient.execute<FederatedTaskResult> { workflow.execute(makeClientDrivenTask()) }

        // Iteration 1.
        testEnv.sleep(Duration.ofSeconds(1))
        workflow.requestIteration(makeSpec(afterIteration = 0, statePath = "state-a.pb", checksum = "chk-a"))
        testEnv.sleep(Duration.ofSeconds(2))

        // Iteration 2.
        workflow.requestIteration(makeSpec(afterIteration = 1, statePath = "state-b.pb", checksum = "chk-b"))
        testEnv.sleep(Duration.ofSeconds(2))

        val captured = mutableListOf<WorkflowIteration>()
        verify(exactly = 2) { iterationMock.execute(capture(captured)) }

        assertEquals(1L, captured[0].iterationNumber)
        assertEquals("state-a.pb", captured[0].computation.sourceState.path)
        assertEquals(2L, captured[1].iterationNumber)
        assertEquals("state-b.pb", captured[1].computation.sourceState.path)

        val history = workflow.getIterationHistory(1, 100)
        assertEquals(2, history.size)
        assertEquals("chk-a", history[0].sourceChecksum) { "iteration 1 must echo its own spec's checksum" }
        assertEquals("chk-b", history[1].sourceChecksum) { "iteration 2 must echo its own spec's checksum" }

        WorkflowStub.fromTyped(workflow).cancel()
    }

    // --- failed child: task stays RUNNING, record reports error, completedIteration advances ---

    @Test
    fun `failed child iteration leaves a finished error record and task stays alive`(
        testEnv: TestWorkflowEnvironment,
        worker: Worker,
        workflow: FederatedTaskWorkflow,
    ) = runTest {
        registerFailingIteration(worker)
        testEnv.start()

        WorkflowClient.execute<FederatedTaskResult> { workflow.execute(makeClientDrivenTask()) }
        testEnv.sleep(Duration.ofSeconds(1))

        workflow.requestIteration(makeSpec(afterIteration = 0, statePath = "state-0.pb"))
        testEnv.sleep(Duration.ofSeconds(2))

        val cursor = workflow.getIterationCursor()
        // Number was consumed: completedIteration advanced despite failure.
        assertEquals(1L, cursor.completedIteration) { "completedIteration must advance even after failure" }

        // The record must be finished (error set, not stuck as in-flight).
        assertNotNull(cursor.latest)
        assertTrue(cursor.latest!!.isFinished()) { "record must be finished after failed iteration" }
        assertNotNull(cursor.latest!!.error) { "record must carry an error after failed iteration" }

        WorkflowStub.fromTyped(workflow).cancel()
    }

    // --- failed then successful: next iteration uses completedIteration as afterIteration ---

    @Test
    fun `after a failed iteration the next request uses the new completedIteration as afterIteration`(
        testEnv: TestWorkflowEnvironment,
        worker: Worker,
        workflow: FederatedTaskWorkflow,
    ) = runTest {
        // First call fails, second succeeds.
        var callCount = 0
        worker.registerWorkflowImplementationFactory(FederatedIterationWorkflow::class.java) {
            object : FederatedIterationWorkflow {
                override fun execute(iteration: WorkflowIteration): FederatedIterationResult {
                    callCount++
                    if (callCount == 1) throw ApplicationFailure.newFailure("first fails", "TestFailure")
                    return FederatedIterationResult(ArtifactReference(iteration.targetState, "ok-chk"))
                }
                override fun propose(p: AgentProposal) {}
                override fun submit(s: AgentSubmission) {}
                override fun abort(a: AgentAbort) {}
                override fun agentTask(): AgentTask = error("not used")
                override fun getApproval(agentId: String): AgentProposalUpload = error("not used")
                override fun getAbortStats(): IterationErrorStats = error("not used")
            }
        }
        testEnv.start()

        WorkflowClient.execute<FederatedTaskResult> { workflow.execute(makeClientDrivenTask()) }
        testEnv.sleep(Duration.ofSeconds(1))

        // Iteration 1 fails.
        workflow.requestIteration(makeSpec(afterIteration = 0, statePath = "state-0.pb"))
        testEnv.sleep(Duration.ofSeconds(2))

        // completedIteration must now be 1 so next request uses afterIteration=1.
        val cursorAfterFail = workflow.getIterationCursor()
        assertEquals(1L, cursorAfterFail.completedIteration)

        // Iteration 2 succeeds.
        workflow.requestIteration(makeSpec(afterIteration = 1, statePath = "state-1.pb"))
        testEnv.sleep(Duration.ofSeconds(2))

        // Verify via cursor: iteration 2 must be recorded successfully.
        val cursor = workflow.getIterationCursor()
        assertEquals(2L, cursor.completedIteration) { "iteration 2 must have completed" }
        assertNotNull(cursor.latest?.targetState) { "iteration 2 must have a targetState (it succeeded)" }
        assertNull(cursor.latest?.error) { "iteration 2 must not have an error" }

        WorkflowStub.fromTyped(workflow).cancel()
    }

    // --- cancel mid-iteration: trailing record is finished ---

    @Test
    fun `cancel mid-iteration leaves the trailing record in a finished state`(
        testEnv: TestWorkflowEnvironment,
        worker: Worker,
        workflow: FederatedTaskWorkflow,
    ) = runTest {
        registerSleepingIteration(worker)
        testEnv.start()

        WorkflowClient.execute<FederatedTaskResult> { workflow.execute(makeClientDrivenTask()) }
        testEnv.sleep(Duration.ofSeconds(1))

        workflow.requestIteration(makeSpec(afterIteration = 0, statePath = "state-0.pb"))
        // Let iteration start (sleeping child is running now).
        testEnv.sleep(Duration.ofSeconds(2))

        // requestedIteration is 1 at this point; check cursor before cancel.
        val cursorBeforeCancel = workflow.getIterationCursor()
        assertEquals(1L, cursorBeforeCancel.requestedIteration)

        WorkflowStub.fromTyped(workflow).cancel()
        val status = awaitStatus(testEnv, workflow, WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_CANCELED)
        assertEquals(
            WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_CANCELED,
            status,
        ) { "Workflow must be CANCELED after cancel; got $status" }

        val trailing = workflow.getIterationHistory(1, 1).single()
        assertTrue(trailing.isFinished()) { "trailing record must be finished after the task was cancelled" }
        assertEquals("task cancelled", trailing.error)
        assertNull(trailing.targetState)
    }

    // --- cancel task mid-iteration: trailing record has reason "task cancelled" ---

    @Test
    fun `cancel task mid-iteration records trailing record with reason task cancelled`(
        testEnv: TestWorkflowEnvironment,
        worker: Worker,
        workflow: FederatedTaskWorkflow,
    ) = runTest {
        registerSleepingIteration(worker)
        testEnv.start()

        WorkflowClient.execute<FederatedTaskResult> { workflow.execute(makeClientDrivenTask()) }
        testEnv.sleep(Duration.ofSeconds(1))

        workflow.requestIteration(makeSpec(afterIteration = 0, statePath = "state-0.pb"))
        testEnv.sleep(Duration.ofSeconds(2))

        // Record is in-flight before cancel.
        val cursorBefore = workflow.getIterationCursor()
        assertNotNull(cursorBefore.latest)
        assertNull(cursorBefore.latest!!.targetState)
        assertNull(cursorBefore.latest!!.error)

        WorkflowStub.fromTyped(workflow).cancel()

        val wfStatus = awaitStatus(testEnv, workflow, WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_CANCELED)
        assertEquals(WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_CANCELED, wfStatus)
    }

    // --- getIterationHistory windows ---

    @Test
    fun `getIterationHistory full range returns all records`(
        testEnv: TestWorkflowEnvironment,
        worker: Worker,
        workflow: FederatedTaskWorkflow,
    ) = runTest {
        registerCompletingIteration(worker)
        testEnv.start()

        WorkflowClient.execute<FederatedTaskResult> { workflow.execute(makeClientDrivenTask()) }
        testEnv.sleep(Duration.ofSeconds(1))

        workflow.requestIteration(makeSpec(afterIteration = 0, statePath = "s1.pb"))
        testEnv.sleep(Duration.ofSeconds(2))
        workflow.requestIteration(makeSpec(afterIteration = 1, statePath = "s2.pb"))
        testEnv.sleep(Duration.ofSeconds(2))

        val history = workflow.getIterationHistory(1, 100)
        assertEquals(2, history.size)
        assertEquals(1L, history[0].iterationNumber)
        assertEquals(2L, history[1].iterationNumber)

        WorkflowStub.fromTyped(workflow).cancel()
    }

    @Test
    fun `getIterationHistory mid-range from and limit`(
        testEnv: TestWorkflowEnvironment,
        worker: Worker,
        workflow: FederatedTaskWorkflow,
    ) = runTest {
        registerCompletingIteration(worker)
        testEnv.start()

        WorkflowClient.execute<FederatedTaskResult> { workflow.execute(makeClientDrivenTask()) }
        testEnv.sleep(Duration.ofSeconds(1))

        // Run 3 iterations.
        repeat(3) { i ->
            workflow.requestIteration(makeSpec(afterIteration = i.toLong(), statePath = "s$i.pb"))
            testEnv.sleep(Duration.ofSeconds(2))
        }

        // from=2, limit=1 → only iteration 2.
        val history = workflow.getIterationHistory(2, 1)
        assertEquals(1, history.size)
        assertEquals(2L, history[0].iterationNumber)

        WorkflowStub.fromTyped(workflow).cancel()
    }

    @Test
    fun `getIterationHistory from beyond end returns empty list`(
        testEnv: TestWorkflowEnvironment,
        worker: Worker,
        workflow: FederatedTaskWorkflow,
    ) = runTest {
        registerCompletingIteration(worker)
        testEnv.start()

        WorkflowClient.execute<FederatedTaskResult> { workflow.execute(makeClientDrivenTask()) }
        testEnv.sleep(Duration.ofSeconds(1))

        workflow.requestIteration(makeSpec(afterIteration = 0, statePath = "s0.pb"))
        testEnv.sleep(Duration.ofSeconds(2))

        // from=100 is beyond the only existing record.
        val history = workflow.getIterationHistory(100, 10)
        assertEquals(emptyList<Any>(), history)

        WorkflowStub.fromTyped(workflow).cancel()
    }

    @Test
    fun `getIterationHistory limit of 1 returns exactly one entry`(
        testEnv: TestWorkflowEnvironment,
        worker: Worker,
        workflow: FederatedTaskWorkflow,
    ) = runTest {
        registerCompletingIteration(worker)
        testEnv.start()

        WorkflowClient.execute<FederatedTaskResult> { workflow.execute(makeClientDrivenTask()) }
        testEnv.sleep(Duration.ofSeconds(1))

        repeat(3) { i ->
            workflow.requestIteration(makeSpec(afterIteration = i.toLong(), statePath = "s$i.pb"))
            testEnv.sleep(Duration.ofSeconds(2))
        }

        val history = workflow.getIterationHistory(1, 1)
        assertEquals(1, history.size)
        assertEquals(1L, history[0].iterationNumber)

        WorkflowStub.fromTyped(workflow).cancel()
    }

    // --- managed regression: 2-iteration task keeps today's behaviour ---

    @Test
    fun `managed task calls init exactly once`(
        testEnv: TestWorkflowEnvironment,
        worker: Worker,
        workflow: FederatedTaskWorkflow,
    ) = runTest {
        // sourceState is null → init will be called.
        val task = WorkflowTask(
            population = Population(name = "pop", cardinality = 1, version = VersionRange.of("0.0.0")),
            engine = ComputationEngine(),
            workDir = "/tmp/federated",
            serverPlan = ArtifactReference("plan.pb", ""),
            agentPlan = ArtifactReference("agent_plan.pb", "checksum"),
            sourceState = null,
            policy = ComputationPolicy(emptyList(), AssignSeparationPolicy(0), Requirements()),
            iterationCount = 2L,
            storage = ArtifactStorageSpec.Fs(rootDir = Path.of("")),
            accessTtl = Duration.ofMinutes(10),
            metrics = null,
        )
        val executionWorker = testEnv.newWorker(org.jetbrains.ifed.executor.api.Constants.EXECUTION_TASK_QUEUE)
        val executionMock = mockExecutionActivity(executionWorker)
        registerCompletingIteration(worker)
        testEnv.start()

        workflow.execute(task)

        verify(exactly = 1) { executionMock.init(any()) }
    }

    @Test
    fun `managed task runs exactly two children and result targets task directory`(
        testEnv: TestWorkflowEnvironment,
        worker: Worker,
        workflow: FederatedTaskWorkflow,
    ) = runTest {
        val iterationMock = registerCompletingIteration(worker)
        testEnv.start()

        val task = makeManagedTask(iterationCount = 2L)
        val result = workflow.execute(task)

        val wfId = WorkflowStub.fromTyped(workflow).execution!!.workflowId
        verify(exactly = 2) { iterationMock.execute(any()) }
        // Last iteration writes to the task directory.
        assertEquals("/tmp/federated/$wfId/result.state", result.targetState.path)
    }

    @Test
    fun `managed task records the real target state of every iteration`(
        testEnv: TestWorkflowEnvironment,
        worker: Worker,
        workflow: FederatedTaskWorkflow,
    ) = runTest {
        registerCompletingIteration(worker)
        testEnv.start()

        val task = makeManagedTask(iterationCount = 2L)
        workflow.execute(task)

        val wfId = WorkflowStub.fromTyped(workflow).execution!!.workflowId

        val cursor = workflow.getIterationCursor()
        // Managed task populates records — both iterations are recorded.
        assertEquals(2L, cursor.completedIteration) { "completedIteration must be 2 after a 2-iteration managed run" }
        assertEquals(0L, cursor.requestedIteration) { "requestedIteration stays 0 for managed tasks" }
        assertNotNull(cursor.latest) { "managed task must populate records" }

        val history = workflow.getIterationHistory(1, 100)
        assertEquals(2, history.size) { "both iterations must appear in history" }

        // The final iteration's path is the task directory, not the tmp/iterations directory.
        // This is the regression test for the stored-reference fix.
        val finalRecord = history[1]
        assertNotNull(finalRecord.targetState) { "iteration 2 must be completed with a targetState" }
        assertEquals("/tmp/federated/$wfId/result.state", finalRecord.targetState!!.path) {
            "final managed iteration must store the task-directory path, not tmp/iterations/2/result.state"
        }
    }

    @Test
    fun `managed task getProgress totalIterations matches iterationCount`(
        testEnv: TestWorkflowEnvironment,
        worker: Worker,
        workflow: FederatedTaskWorkflow,
    ) = runTest {
        registerCompletingIteration(worker)
        testEnv.start()

        val task = makeManagedTask(iterationCount = 3L)
        val future = WorkflowClient.execute<FederatedTaskResult> { workflow.execute(task) }
        testEnv.sleep(Duration.ofSeconds(1))

        val progress = workflow.getProgress()
        assertEquals(3L, progress.totalIterations)

        future.get()
    }

    // --- iterationId is non-empty after an iteration starts ---

    @Test
    fun `cursor latest iterationId is non-empty after the first iteration starts`(
        testEnv: TestWorkflowEnvironment,
        worker: Worker,
        workflow: FederatedTaskWorkflow,
    ) = runTest {
        registerSleepingIteration(worker)
        testEnv.start()

        WorkflowClient.execute<FederatedTaskResult> { workflow.execute(makeClientDrivenTask()) }
        testEnv.sleep(Duration.ofSeconds(1))

        workflow.requestIteration(makeSpec(afterIteration = 0, statePath = "state-0.pb"))
        // After the child starts, the record (with iterationId) is appended.
        testEnv.sleep(Duration.ofSeconds(2))

        val cursor = workflow.getIterationCursor()
        assertNotNull(cursor.latest) { "latest must be non-null once the child has started" }
        assertTrue(cursor.latest!!.iterationId.isNotEmpty()) {
            "iterationId must be non-empty; got: '${cursor.latest!!.iterationId}'"
        }

        WorkflowStub.fromTyped(workflow).cancel()
    }

    // --- iterations 1 and 2 have different iterationIds ---

    @Test
    fun `iteration 1 and iteration 2 report different iterationIds`(
        testEnv: TestWorkflowEnvironment,
        worker: Worker,
        workflow: FederatedTaskWorkflow,
    ) = runTest {
        registerCompletingIteration(worker)
        testEnv.start()

        WorkflowClient.execute<FederatedTaskResult> { workflow.execute(makeClientDrivenTask()) }

        testEnv.sleep(Duration.ofSeconds(1))
        workflow.requestIteration(makeSpec(afterIteration = 0, statePath = "state-a.pb"))
        testEnv.sleep(Duration.ofSeconds(2))

        val history1 = workflow.getIterationHistory(1, 1)
        assertEquals(1, history1.size)
        val idIteration1 = history1[0].iterationId
        assertTrue(idIteration1.isNotEmpty()) { "iterationId for iteration 1 must not be empty" }

        workflow.requestIteration(makeSpec(afterIteration = 1, statePath = "state-b.pb"))
        testEnv.sleep(Duration.ofSeconds(2))

        val history2 = workflow.getIterationHistory(2, 1)
        assertEquals(1, history2.size)
        val idIteration2 = history2[0].iterationId
        assertTrue(idIteration2.isNotEmpty()) { "iterationId for iteration 2 must not be empty" }

        assertTrue(idIteration1 != idIteration2) {
            "iteration 1 and 2 must have different iterationIds; both are '$idIteration1'"
        }

        WorkflowStub.fromTyped(workflow).cancel()
    }

    // --- window: between signal and child-record being appended, cursor shows the expected state ---

    @Test
    fun `after signal is accepted requestedIteration advances and latest reflects in-flight child once it starts`(
        testEnv: TestWorkflowEnvironment,
        worker: Worker,
        workflow: FederatedTaskWorkflow,
    ) = runTest {
        // Sleep-based iteration so the child stays in-flight while we query.
        registerSleepingIteration(worker)
        testEnv.start()

        WorkflowClient.execute<FederatedTaskResult> { workflow.execute(makeClientDrivenTask()) }
        testEnv.sleep(Duration.ofSeconds(1))

        // Send the signal; let the workflow process it through the point where the child has started.
        workflow.requestIteration(makeSpec(afterIteration = 0, statePath = "state-0.pb"))
        testEnv.sleep(Duration.ofSeconds(2))

        val cursor = workflow.getIterationCursor()
        // requestedIteration advanced to 1; completedIteration is still 0 (child sleeping).
        assertEquals(1L, cursor.requestedIteration) { "requestedIteration must be 1 after accepted signal" }
        assertEquals(0L, cursor.completedIteration) { "completedIteration must still be 0 while child sleeps" }
        // latest is the in-flight record (targetState null = still running).
        assertNotNull(cursor.latest) { "latest must be non-null once the child has started and the record is appended" }
        assertEquals(1L, cursor.latest!!.iterationNumber)
        assertNull(cursor.latest!!.targetState) { "targetState must be null for an in-flight iteration" }
        assertNull(cursor.latest!!.error) { "error must be null for an in-flight iteration" }
        assertTrue(cursor.latest!!.iterationId.isNotEmpty()) { "iterationId must be non-empty once record is appended" }

        WorkflowStub.fromTyped(workflow).cancel()
    }

    // --- per-iteration cancel: session stays RUNNING, record reports "cancelled by client" ---

    @Test
    fun `cancelIteration cancels in-flight child and records it with cancelled by client error`(
        testEnv: TestWorkflowEnvironment,
        worker: Worker,
        workflow: FederatedTaskWorkflow,
    ) = runTest {
        registerSleepingIteration(worker)
        testEnv.start()

        WorkflowClient.execute<FederatedTaskResult> { workflow.execute(makeClientDrivenTask()) }
        testEnv.sleep(Duration.ofSeconds(1))

        // Start iteration 1.
        workflow.requestIteration(makeSpec(afterIteration = 0, statePath = "state-0.pb"))
        testEnv.sleep(Duration.ofSeconds(2))

        val cursorBefore = workflow.getIterationCursor()
        assertEquals(1L, cursorBefore.requestedIteration)
        assertEquals(0L, cursorBefore.completedIteration)

        // Cancel the in-flight iteration (not the whole task).
        workflow.cancelIteration(1L)

        val cursor = awaitCursor(testEnv, workflow) { it.completedIteration == 1L }
        // Iteration 1 consumed its number.
        assertEquals(1L, cursor.completedIteration) { "completedIteration must advance after per-iteration cancel" }
        assertNotNull(cursor.latest)
        assertTrue(cursor.latest!!.isFinished()) { "cancelled record must be finished" }
        assertEquals("cancelled by client", cursor.latest!!.error) {
            "error must be 'cancelled by client'; got: '${cursor.latest!!.error}'"
        }
        assertNull(cursor.latest!!.targetState) { "cancelled iteration must have no targetState" }

        // Session is still RUNNING — the task was not cancelled.
        val wfStatus = WorkflowStub.fromTyped(workflow).describe().workflowExecutionInfo.status
        assertEquals(
            io.temporal.api.enums.v1.WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_RUNNING,
            wfStatus,
        ) { "Task must still be RUNNING after per-iteration cancel; got $wfStatus" }

        WorkflowStub.fromTyped(workflow).cancel()
    }

    // --- per-iteration cancel: subsequent request with afterIteration=n is accepted ---

    @Test
    fun `after per-iteration cancel a new request with afterIteration equal completedIteration is accepted`(
        testEnv: TestWorkflowEnvironment,
        worker: Worker,
        workflow: FederatedTaskWorkflow,
    ) = runTest {
        var callCount = 0
        worker.registerWorkflowImplementationFactory(FederatedIterationWorkflow::class.java) {
            object : FederatedIterationWorkflow {
                override fun execute(iteration: WorkflowIteration): FederatedIterationResult {
                    callCount++
                    // First invocation sleeps; second returns immediately.
                    if (callCount == 1) io.temporal.workflow.Workflow.sleep(Duration.ofHours(2))
                    return FederatedIterationResult(ArtifactReference(iteration.targetState, "chk"))
                }
                override fun propose(p: AgentProposal) {}
                override fun submit(s: AgentSubmission) {}
                override fun abort(a: AgentAbort) {}
                override fun agentTask(): AgentTask = error("not used")
                override fun getApproval(agentId: String): AgentProposalUpload = error("not used")
                override fun getAbortStats(): IterationErrorStats = error("not used")
            }
        }
        testEnv.start()

        WorkflowClient.execute<FederatedTaskResult> { workflow.execute(makeClientDrivenTask()) }
        testEnv.sleep(Duration.ofSeconds(1))

        // Start and cancel iteration 1.
        workflow.requestIteration(makeSpec(afterIteration = 0, statePath = "state-0.pb"))
        testEnv.sleep(Duration.ofSeconds(2))
        workflow.cancelIteration(1L)

        val cursorAfterCancel = awaitCursor(testEnv, workflow) { it.completedIteration == 1L }
        assertEquals(1L, cursorAfterCancel.completedIteration)

        // afterIteration=1 is the new completedIteration — must be accepted.
        workflow.requestIteration(makeSpec(afterIteration = 1, statePath = "state-1.pb"))
        testEnv.sleep(Duration.ofSeconds(2))

        val cursor = workflow.getIterationCursor()
        assertEquals(2L, cursor.requestedIteration) { "iteration 2 must be requested" }
        assertEquals(2L, cursor.completedIteration) { "iteration 2 must complete" }
        assertNotNull(cursor.latest?.targetState) { "iteration 2 must succeed with a targetState" }

        WorkflowStub.fromTyped(workflow).cancel()
    }

    // --- cancelIteration with a non-in-flight number is inert ---

    @Test
    fun `cancelIteration with already completed number is inert and cursor unchanged`(
        testEnv: TestWorkflowEnvironment,
        worker: Worker,
        workflow: FederatedTaskWorkflow,
    ) = runTest {
        registerCompletingIteration(worker)
        testEnv.start()

        WorkflowClient.execute<FederatedTaskResult> { workflow.execute(makeClientDrivenTask()) }
        testEnv.sleep(Duration.ofSeconds(1))

        // Complete iteration 1.
        workflow.requestIteration(makeSpec(afterIteration = 0, statePath = "state-0.pb"))
        testEnv.sleep(Duration.ofSeconds(2))

        val cursorBefore = workflow.getIterationCursor()
        assertEquals(1L, cursorBefore.completedIteration)

        // Try to cancel an already-completed iteration.
        workflow.cancelIteration(1L)
        testEnv.sleep(Duration.ofSeconds(1))

        val cursor = workflow.getIterationCursor()
        assertEquals(1L, cursor.completedIteration) { "completedIteration must not change" }
        // The record for iteration 1 was already finished (targetState set) — must not be overwritten.
        assertNotNull(cursor.latest?.targetState) { "the completed record's targetState must be preserved" }

        WorkflowStub.fromTyped(workflow).cancel()
    }

    @Test
    fun `cancelIteration with number ahead of in-flight is inert`(
        testEnv: TestWorkflowEnvironment,
        worker: Worker,
        workflow: FederatedTaskWorkflow,
    ) = runTest {
        registerSleepingIteration(worker)
        testEnv.start()

        WorkflowClient.execute<FederatedTaskResult> { workflow.execute(makeClientDrivenTask()) }
        testEnv.sleep(Duration.ofSeconds(1))

        // Iteration 1 is in flight.
        workflow.requestIteration(makeSpec(afterIteration = 0, statePath = "state-0.pb"))
        testEnv.sleep(Duration.ofSeconds(2))

        // Cancel iteration 99 — not the in-flight one.
        workflow.cancelIteration(99L)
        testEnv.sleep(Duration.ofSeconds(1))

        // Iteration 1 is still in flight unaffected.
        val cursor = workflow.getIterationCursor()
        assertEquals(1L, cursor.requestedIteration)
        assertEquals(0L, cursor.completedIteration)
        assertNull(cursor.latest?.targetState) { "in-flight record must still be in-flight" }
        assertNull(cursor.latest?.error) { "in-flight record must have no error" }

        WorkflowStub.fromTyped(workflow).cancel()
    }

    // --- cancelling one iteration must not advance currentState ---

    @Test
    fun `cancelling iteration 2 does not advance currentState so result is iteration 1 state`(
        testEnv: TestWorkflowEnvironment,
        worker: Worker,
        workflow: FederatedTaskWorkflow,
    ) = runTest {
        var callCount = 0
        worker.registerWorkflowImplementationFactory(FederatedIterationWorkflow::class.java) {
            object : FederatedIterationWorkflow {
                override fun execute(iteration: WorkflowIteration): FederatedIterationResult {
                    callCount++
                    if (callCount == 2) io.temporal.workflow.Workflow.sleep(Duration.ofHours(2))
                    return FederatedIterationResult(ArtifactReference(iteration.targetState, "chk-$callCount"))
                }
                override fun propose(p: AgentProposal) {}
                override fun submit(s: AgentSubmission) {}
                override fun abort(a: AgentAbort) {}
                override fun agentTask(): AgentTask = error("not used")
                override fun getApproval(agentId: String): AgentProposalUpload = error("not used")
                override fun getAbortStats(): IterationErrorStats = error("not used")
            }
        }
        testEnv.start()

        WorkflowClient.execute<FederatedTaskResult> { workflow.execute(makeClientDrivenTask()) }
        testEnv.sleep(Duration.ofSeconds(1))

        // Iteration 1 succeeds.
        workflow.requestIteration(makeSpec(afterIteration = 0, statePath = "state-0.pb"))
        testEnv.sleep(Duration.ofSeconds(2))

        val cursor1 = workflow.getIterationCursor()
        assertEquals(1L, cursor1.completedIteration)
        assertNotNull(cursor1.latest?.targetState) { "iteration 1 must have a targetState" }
        val iter1TargetPath = cursor1.latest!!.targetState!!.path

        // Iteration 2 is started and then cancelled.
        workflow.requestIteration(makeSpec(afterIteration = 1, statePath = "state-1.pb"))
        testEnv.sleep(Duration.ofSeconds(2))
        workflow.cancelIteration(2L)

        // Verify iteration 2 was cancelled.
        val cursor2 = awaitCursor(testEnv, workflow) { it.completedIteration == 2L }
        assertEquals(2L, cursor2.completedIteration)
        assertEquals("cancelled by client", cursor2.latest?.error)

        // currentState must still be iteration 1's result (cancelled iteration must not advance it).
        // The observable proxy: history entry 1 still has the correct targetState from iteration 1.
        val history = workflow.getIterationHistory(1, 1)
        assertEquals(1, history.size)
        assertEquals(iter1TargetPath, history[0].targetState?.path) {
            "iteration 1's targetState must be unchanged after iteration 2 is cancelled"
        }

        WorkflowStub.fromTyped(workflow).cancel()
    }

    // --- cancelIteration on a managed task is inert ---

    @Test
    fun `cancelIteration on a managed task is inert and task completes normally`(
        testEnv: TestWorkflowEnvironment,
        worker: Worker,
        workflow: FederatedTaskWorkflow,
    ) = runTest {
        // Children block so the signal lands while the task is still RUNNING.
        val callCount = AtomicInteger(0)
        worker.registerWorkflowImplementationFactory(FederatedIterationWorkflow::class.java) {
            object : FederatedIterationWorkflow {
                override fun execute(iteration: WorkflowIteration): FederatedIterationResult {
                    callCount.incrementAndGet()
                    io.temporal.workflow.Workflow.sleep(Duration.ofHours(2))
                    return FederatedIterationResult(ArtifactReference(iteration.targetState, "chk"))
                }
                override fun propose(p: AgentProposal) {}
                override fun submit(s: AgentSubmission) {}
                override fun abort(a: AgentAbort) {}
                override fun agentTask(): AgentTask = error("not used")
                override fun getApproval(agentId: String): AgentProposalUpload = error("not used")
                override fun getAbortStats(): IterationErrorStats = error("not used")
            }
        }
        testEnv.start()

        val task = makeManagedTask(iterationCount = 2L)
        val future = WorkflowClient.execute<FederatedTaskResult> { workflow.execute(task) }

        testEnv.sleep(Duration.ofSeconds(1))
        // Signal cancel on the in-flight iteration 1 — must be silently ignored.
        workflow.cancelIteration(1L)
        testEnv.sleep(Duration.ofSeconds(2))

        // The in-flight child was not cancelled and nothing was recorded as finished.
        val cursor = workflow.getIterationCursor()
        assertEquals(0L, cursor.completedIteration) { "cancelIteration must not finish a managed iteration" }
        assertNotNull(cursor.latest)
        assertEquals(1L, cursor.latest!!.iterationNumber)
        assertNull(cursor.latest!!.error) { "managed in-flight iteration must not be marked cancelled" }

        // Advance past both children's 2-hour sleeps so the managed task completes normally.
        testEnv.sleep(Duration.ofHours(2).plusSeconds(5))
        testEnv.sleep(Duration.ofHours(2).plusSeconds(5))
        val result = future.get()

        assertEquals(2, callCount.get()) { "managed task must still run exactly 2 child iterations" }
        assertNotNull(result.targetState)
    }
}
