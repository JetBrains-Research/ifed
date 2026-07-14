package org.jetbrains.ifed.driver.core

import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowStub
import io.temporal.client.WorkflowUpdateException
import io.temporal.common.converter.DataConverter
import io.temporal.testing.TestWorkflowEnvironment
import io.temporal.testing.TestWorkflowExtension
import io.temporal.worker.Worker
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.common.types.AssignSeparationPolicy
import org.jetbrains.ifed.common.types.ComputationPolicy
import org.jetbrains.ifed.common.types.Requirements
import org.jetbrains.ifed.driver.api.http.FederatedIterationResult
import org.jetbrains.ifed.driver.api.http.FederatedTaskResult
import org.jetbrains.ifed.driver.api.http.TaskState
import org.jetbrains.ifed.driver.api.temporal.CompleteRequest
import org.jetbrains.ifed.driver.api.temporal.FederatedIterationWorkflow
import org.jetbrains.ifed.driver.api.temporal.FederatedTaskWorkflow
import org.jetbrains.ifed.driver.api.temporal.RolloverState
import org.jetbrains.ifed.driver.api.temporal.RoundSubmission
import org.jetbrains.ifed.driver.api.temporal.IterationProgress
import org.jetbrains.ifed.driver.api.http.IterationPhase
import org.jetbrains.ifed.driver.api.temporal.WorkflowIteration
import org.jetbrains.ifed.driver.api.temporal.WorkflowTask
import org.jetbrains.ifed.assigner.api.http.ErrorCategory
import org.jetbrains.ifed.assigner.api.http.ErrorPhase
import org.jetbrains.ifed.assigner.api.http.IterationErrorStats
import org.jetbrains.ifed.engine.api.common.ComputationEngine
import org.jetbrains.ifed.population.Population
import org.jetbrains.ifed.population.VersionRange
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import java.time.Duration

/** Covers the acknowledged-update lifecycle: validators, task states, idle deadline, drain-on-complete,
 * unbounded execution, and continue-as-new rollover restore. */
class FederatedTaskWorkflowUpdateTest {
  @RegisterExtension
  val ext: TestWorkflowExtension = TestWorkflowExtension.newBuilder()
    .registerWorkflowImplementationTypes(FederatedTaskWorkflowImpl::class.java)
    .setActivityImplementations(NoOpRoundCatalog())
    .setDoNotStart(true)
    .build()

  // ---- happy path + state machine ----

  @Test
  fun `submitRound update runs sequential rounds and getTaskState transitions`(
    testEnv: TestWorkflowEnvironment, worker: Worker, workflow: FederatedTaskWorkflow,
  ) {
    mockFederatedIterationWorkflow(worker).also { testEnv.start() }
    WorkflowClient.start { workflow.execute(makeTask(iterationCount = 5, interactive = true)) }
    val w = WorkflowStub.fromTyped(workflow).execution!!.workflowId

    val ack = workflow.submitRound(RoundSubmission(1, "r1.state", "c1", false))
    assertEquals(1, ack.round)
    testEnv.sleep(Duration.ofSeconds(1))
    assertEquals(true, workflow.getRound(1).ready)
    assertEquals(TaskState.WAITING_FOR_ROUND_INPUT, workflow.getTaskState())

    workflow.submitRound(RoundSubmission(2, "r2.state", "c2", false))
    testEnv.sleep(Duration.ofSeconds(1))
    assertEquals(true, workflow.getRound(2).ready)

    workflow.complete(CompleteRequest(false))
    val result = WorkflowStub.fromTyped(workflow).getResult(FederatedTaskResult::class.java)
    assertEquals("/tmp/federated/$w/tmp/iterations/2/result.state", result.targetState.path)
    assertEquals(TaskState.SUCCEEDED, workflow.getTaskState())
  }

  // ---- validator matrix ----

  @Test
  fun `submitRound rejects a second round while one is in progress`(
    testEnv: TestWorkflowEnvironment, worker: Worker, workflow: FederatedTaskWorkflow,
  ) {
    registerSlowIteration(worker); testEnv.start()
    WorkflowClient.start { workflow.execute(makeTask(iterationCount = 5, interactive = true)) }
    workflow.submitRound(RoundSubmission(1, "r1.state", "c1", false))
    // Round 1 is now executing (slow child); a second submit must be rejected.
    assertEquals("ROUND_IN_PROGRESS", rejectionCode { workflow.submitRound(RoundSubmission(2, "r2.state", "c2", false)) })
  }

  @Test
  fun `submitRound rejects an out-of-order round`(
    testEnv: TestWorkflowEnvironment, worker: Worker, workflow: FederatedTaskWorkflow,
  ) {
    mockFederatedIterationWorkflow(worker).also { testEnv.start() }
    WorkflowClient.start { workflow.execute(makeTask(iterationCount = 5, interactive = true)) }
    assertEquals("OUT_OF_ORDER", rejectionCode { workflow.submitRound(RoundSubmission(3, "r3.state", "c3", false)) })
  }

  @Test
  fun `submitRound rejects useInit beyond round 1`(
    testEnv: TestWorkflowEnvironment, worker: Worker, workflow: FederatedTaskWorkflow,
  ) {
    mockFederatedIterationWorkflow(worker).also { testEnv.start() }
    WorkflowClient.start { workflow.execute(makeTask(iterationCount = 5, interactive = true)) }
    workflow.submitRound(RoundSubmission(1, "r1.state", "c1", false)) // normal round 1
    testEnv.sleep(Duration.ofSeconds(1))
    // Round 2 must not request the init state.
    assertEquals("USE_INIT_ONLY_ROUND_1", rejectionCode { workflow.submitRound(RoundSubmission(2, "", "", true)) })
  }

  @Test
  fun `submitRound rejects an already-finalized round`(
    testEnv: TestWorkflowEnvironment, worker: Worker, workflow: FederatedTaskWorkflow,
  ) {
    mockFederatedIterationWorkflow(worker).also { testEnv.start() }
    WorkflowClient.start { workflow.execute(makeTask(iterationCount = 5, interactive = true)) }
    workflow.submitRound(RoundSubmission(1, "r1.state", "c1", false))
    testEnv.sleep(Duration.ofSeconds(1))
    assertEquals("ALREADY_FINALIZED", rejectionCode { workflow.submitRound(RoundSubmission(1, "r1.state", "c1", false)) })
  }

  @Test
  fun `submitRound and complete are rejected on a non-interactive task`(
    testEnv: TestWorkflowEnvironment, worker: Worker, workflow: FederatedTaskWorkflow,
  ) {
    registerSlowIteration(worker); testEnv.start()
    WorkflowClient.start { workflow.execute(makeTask(sourceState = "src", iterationCount = 3, interactive = false)) }
    assertEquals("NOT_INTERACTIVE", rejectionCode { workflow.submitRound(RoundSubmission(1, "x", "y", false)) })
    assertEquals("NOT_INTERACTIVE", rejectionCode { workflow.complete(CompleteRequest(false)) })
  }

  // ---- completion semantics ----

  @Test
  fun `complete drains an in-flight round then succeeds with that round's state`(
    testEnv: TestWorkflowEnvironment, worker: Worker, workflow: FederatedTaskWorkflow,
  ) {
    registerSlowIteration(worker, Duration.ofSeconds(30)); testEnv.start()
    WorkflowClient.start { workflow.execute(makeTask(iterationCount = 5, interactive = true)) }
    val w = WorkflowStub.fromTyped(workflow).execution!!.workflowId
    workflow.submitRound(RoundSubmission(1, "r1.state", "c1", false))
    // Complete while round 1 is executing: it must drain (finish round 1) before succeeding.
    workflow.complete(CompleteRequest(false))
    val result = WorkflowStub.fromTyped(workflow).getResult(FederatedTaskResult::class.java)
    assertEquals("/tmp/federated/$w/tmp/iterations/1/result.state", result.targetState.path)
    assertEquals(TaskState.SUCCEEDED, workflow.getTaskState())
  }

  @Test
  fun `complete is idempotent and allows no-result completion before round 1`(
    testEnv: TestWorkflowEnvironment, worker: Worker, workflow: FederatedTaskWorkflow,
  ) {
    mockFederatedIterationWorkflow(worker).also { testEnv.start() }
    WorkflowClient.start { workflow.execute(makeTask(iterationCount = 3, interactive = true)) }
    workflow.complete(CompleteRequest(false))
    workflow.complete(CompleteRequest(false)) // idempotent: no error
    val result = WorkflowStub.fromTyped(workflow).getResult(FederatedTaskResult::class.java)
    assertNull(result)
    assertEquals(TaskState.SUCCEEDED, workflow.getTaskState())
  }

  // ---- idle deadline ----

  @Test
  fun `idle deadline exceeded ends the task`(
    testEnv: TestWorkflowEnvironment, worker: Worker, workflow: FederatedTaskWorkflow,
  ) {
    mockFederatedIterationWorkflow(worker).also { testEnv.start() }
    WorkflowClient.start {
      workflow.execute(makeTask(iterationCount = 5, interactive = true, idleDeadline = Duration.ofMinutes(5)))
    }
    // No input ever arrives; time-skipping advances past the idle budget.
    val e = assertThrows(Exception::class.java) {
      WorkflowStub.fromTyped(workflow).getResult(FederatedTaskResult::class.java)
    }
    assertTrue(
      generateSequence(e as Throwable) { it.cause }.any { it.message?.contains("Idle deadline") == true },
      "expected IdleDeadlineExceeded, got: $e",
    )
  }

  // ---- unbounded ----

  @Test
  fun `unbounded interactive task runs many rounds then completes`(
    testEnv: TestWorkflowEnvironment, worker: Worker, workflow: FederatedTaskWorkflow,
  ) {
    mockFederatedIterationWorkflow(worker).also { testEnv.start() }
    WorkflowClient.start { workflow.execute(makeTask(iterationCount = null, interactive = true)) }
    val w = WorkflowStub.fromTyped(workflow).execution!!.workflowId
    for (r in 1..4L) {
      workflow.submitRound(RoundSubmission(r, "r$r.state", "c$r", false))
      testEnv.sleep(Duration.ofSeconds(1))
      assertEquals(true, workflow.getRound(r).ready)
    }
    workflow.complete(CompleteRequest(false))
    val result = WorkflowStub.fromTyped(workflow).getResult(FederatedTaskResult::class.java)
    assertEquals("/tmp/federated/$w/tmp/iterations/4/result.state", result.targetState.path)
  }

  // ---- continue-as-new rollover restore ----

  @Test
  fun `rollover restore continues from the prior completed round`(
    testEnv: TestWorkflowEnvironment, worker: Worker, workflow: FederatedTaskWorkflow,
  ) {
    mockFederatedIterationWorkflow(worker).also { testEnv.start() }
    // Simulate a post-continue-as-new run: two rounds already finalized, waiting for round 3.
    val rollover = RolloverState(
      completedRounds = 2,
      currentState = ArtifactReference("/tmp/federated/prev/tmp/iterations/2/result.state", "c2"),
      taskState = TaskState.WAITING_FOR_ROUND_INPUT,
      accumulatedIdleMillis = 0,
      completeRequested = false,
      pendingRound = null,
      outstandingRound = null,
      errorStats = emptyList(),
      progress = IterationProgress(2, 0, IterationPhase.FINALIZE, 0, 0),
    )
    WorkflowClient.start {
      workflow.execute(makeTask(iterationCount = null, interactive = true, rollover = rollover))
    }
    val w = WorkflowStub.fromTyped(workflow).execution!!.workflowId

    // The next legal round is 3 (completedRounds+1); submitting 1 must be rejected as finalized.
    assertEquals("ALREADY_FINALIZED", rejectionCode { workflow.submitRound(RoundSubmission(1, "r1", "c1", false)) })

    workflow.submitRound(RoundSubmission(3, "r3.state", "c3", false))
    testEnv.sleep(Duration.ofSeconds(1))
    assertEquals(true, workflow.getRound(3).ready)
    workflow.complete(CompleteRequest(false))
    val result = WorkflowStub.fromTyped(workflow).getResult(FederatedTaskResult::class.java)
    assertEquals("/tmp/federated/$w/tmp/iterations/3/result.state", result.targetState.path)
  }

  // ---- continue-as-new payload serialization ----

  @Test
  fun `continue-as-new payload round-trips through the Temporal data converter`() {
    // Workflow.continueAsNew(task.copy(rollover = snapshot())) hands the WorkflowTask — carrying a
    // fully-populated RolloverState — to Temporal's data converter to become the next run's input.
    // If that payload does not serialize/deserialize faithfully, cross-run continuity silently
    // breaks. Round-trip it through the exact converter Temporal uses and assert the carried state
    // survives field-for-field (nested progress, error stats, maps, refs, and the scalar guards).
    val rollover = RolloverState(
      completedRounds = 7,
      currentState = ArtifactReference("/tmp/federated/prev/tmp/iterations/7/result.state", "chk7"),
      taskState = TaskState.RUNNING,
      accumulatedIdleMillis = 123_456,
      completeRequested = true,
      pendingRound = null,
      outstandingRound = 8,
      errorStats = listOf(
        IterationErrorStats(
          iteration = 4,
          totalReports = 3,
          distinctFailedAgents = 2,
          countsByPhase = mapOf(ErrorPhase.FEDERATE to 2, ErrorPhase.SUBMIT to 1),
          countsByCategory = mapOf(ErrorCategory.NETWORK to 2, ErrorCategory.TIMEOUT to 1),
          distinctAgentIds = listOf("agent-a", "agent-b"),
        ),
      ),
      progress = IterationProgress(7, 0, IterationPhase.AGGREGATE, 3, 5),
    )
    val task = makeTask(iterationCount = null, interactive = true, rollover = rollover)

    val dc = DataConverter.getDefaultInstance()
    val payload = dc.toPayload(task).get()
    val restored = dc.fromPayload(payload, WorkflowTask::class.java, WorkflowTask::class.java)

    // The carried CAN state is the continuity-critical part — assert it deep-equals.
    assertEquals(rollover, restored.rollover)
    // And the task envelope fields the next run reads before restore.
    assertEquals(task.iterationCount, restored.iterationCount)
    assertEquals(task.interactive, restored.interactive)
    assertEquals(task.roundRetention, restored.roundRetention)
    assertEquals(task.idleDeadline, restored.idleDeadline)
  }

  // ---- helpers ----

  private fun rejectionCode(op: () -> Unit): String {
    // The validator carries its code as a "[CODE] ..." message prefix (ApplicationFailure.type is
    // not preserved across a validator rejection round-trip).
    val e = assertThrows(WorkflowUpdateException::class.java) { op() }
    val rx = Regex("\\[([A-Z0-9_]+)]")
    val msg = generateSequence(e as Throwable) { it.cause }.mapNotNull { it.message }.firstOrNull { rx.containsMatchIn(it) }
      ?: error("no [CODE] message in $e")
    return rx.find(msg)!!.groupValues[1]
  }

  private fun registerSlowIteration(worker: Worker, sleep: Duration = Duration.ofMinutes(5)) {
    worker.registerWorkflowImplementationFactory(FederatedIterationWorkflow::class.java) {
      object : FederatedIterationWorkflow {
        override fun execute(iteration: WorkflowIteration): FederatedIterationResult {
          io.temporal.workflow.Workflow.sleep(sleep)
          return FederatedIterationResult(ArtifactReference(iteration.targetState, "chk"))
        }
        override fun propose(proposal: org.jetbrains.ifed.assigner.api.http.AgentProposal) {}
        override fun submit(submission: org.jetbrains.ifed.assigner.api.http.AgentSubmission) {}
        override fun abort(abort: org.jetbrains.ifed.assigner.api.http.AgentAbort) {}
        override fun agentTask() = error("not used")
        override fun getApproval(agentId: String) = error("not used")
        override fun getAbortStats() = error("not used")
      }
    }
  }

  private fun makeTask(
    sourceState: String? = null,
    iterationCount: Long? = 1,
    population: String = "",
    serverPlan: String = "",
    interactive: Boolean = false,
    roundInputTimeout: Duration = Duration.ofHours(1),
    idleDeadline: Duration? = null,
    rollover: RolloverState? = null,
  ) = WorkflowTask(
    population = Population(name = population, cardinality = 0, version = VersionRange.of("0.0.0")),
    engine = ComputationEngine(),
    workDir = "/tmp/federated",
    serverPlan = ArtifactReference(serverPlan, ""),
    agentPlan = ArtifactReference("agent_plan", "checksum"),
    sourceState = sourceState?.let { ArtifactReference(sourceState, "") },
    policy = ComputationPolicy(emptyList(), AssignSeparationPolicy(0), Requirements()),
    iterationCount = iterationCount,
    storage = ArtifactStorageSpec.Fs(rootDir = java.nio.file.Path.of("")),
    accessTtl = Duration.ofMinutes(10),
    interactive = interactive,
    roundInputTimeout = roundInputTimeout,
    idleDeadline = idleDeadline,
    roundRetention = Duration.ofDays(7),
    rollover = rollover,
  )
}
