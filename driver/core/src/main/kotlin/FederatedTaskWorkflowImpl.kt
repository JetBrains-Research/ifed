package org.jetbrains.ifed.driver.core

import io.temporal.failure.ApplicationFailure
import io.temporal.failure.CanceledFailure
import io.temporal.workflow.ChildWorkflowOptions
import io.temporal.workflow.Workflow
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.assigner.api.http.ErrorCategory
import org.jetbrains.ifed.assigner.api.http.ErrorPhase
import org.jetbrains.ifed.assigner.api.http.IterationErrorStats
import org.jetbrains.ifed.assigner.api.http.TaskErrorStats
import org.jetbrains.ifed.driver.api.http.FederatedTaskResult
import org.jetbrains.ifed.driver.api.http.IterationPhase
import org.jetbrains.ifed.driver.api.http.TaskState
import org.jetbrains.ifed.driver.api.temporal.*
import org.jetbrains.ifed.executor.api.InitArgs
import java.nio.file.Path
import java.time.Duration

/**
 * Federated task workflow. Interactive tasks are driven by acknowledged Temporal Updates
 * (`submitRound`/`complete`) with an explicit lifecycle state machine, an optional idle deadline,
 * one-outstanding-round enforcement, drain-on-complete, and safe continue-as-new for genuinely
 * unbounded runs. Deprecated signal/query shims are retained for the current SDK's stub.
 *
 * Race-freedom rests on two invariants: all rejection logic lives in the (read-only, non-blocking)
 * validators, and the update handlers mutate scalar guard fields synchronously with **no await**,
 * so validation + a handler's mutation run atomically within one workflow task and every validator
 * observes all prior accepted mutations.
 *
 * Deploy note: this rewrite changes execute()'s command stream, so replaying a pre-rewrite in-flight
 * history against this code is not deterministic-compatible. Drain the driver task queue before
 * rolling the new worker (driver task workflows are bounded by a 24h run timeout).
 */
class FederatedTaskWorkflowImpl : FederatedTaskWorkflow {
  companion object {
    private val log = Workflow.getLogger(FederatedTaskWorkflowImpl::class.java)
    const val CONTINUE_AS_NEW_HISTORY_THRESHOLD = 5000L
    private const val IDLE_FAILURE_TYPE = "IdleDeadlineExceeded"
    private const val ROUND_TIMEOUT_FAILURE_TYPE = "RoundInputTimeout"
  }

  // --- progress + error stats (child->parent signal channel, unchanged) ---
  private var progress: IterationProgress = IterationProgress(0, 0, IterationPhase.INIT, 0, 0)
  private val iterationErrorStats = mutableMapOf<Long, IterationErrorStats>()

  // --- lifecycle state machine + guard fields (validator/handler visible) ---
  private var taskState: TaskState = TaskState.STARTING
  private var completedRounds: Long = 0
  private var outstandingRound: Long? = null
  private var pendingRound: RoundSubmission? = null
  private var completeRequested = false
  private var currentState: ArtifactReference? = null
  private var accumulatedIdleMillis: Long = 0

  // Captured from the task argument at execute() start (before any suspension) so validators,
  // which cannot read the workflow method's argument, can rely on them.
  private var interactive = false
  private var iterationCap: Long? = null

  // Deprecated getRound compat shim: bounded, insertion-ordered, deterministic; not carried across CAN.
  private val recentRounds = object : LinkedHashMap<Long, ArtifactReference>(64, 0.75f, true) {
    override fun removeEldestEntry(eldest: Map.Entry<Long, ArtifactReference>) = size > 256
  }

  // ---------------------------------------------------------------------------------------------
  // Queries
  // ---------------------------------------------------------------------------------------------

  override fun getTaskState(): TaskState = taskState

  override fun getProgress(): IterationProgress = progress

  override fun getRound(iteration: Long): RoundResultInfo {
    val ref = recentRounds[iteration]
      ?: return RoundResultInfo(iteration = iteration, ready = false, path = "", checksum = "")
    return RoundResultInfo(iteration = iteration, ready = true, path = ref.path, checksum = ref.checksum)
  }

  override fun getErrorStats(): TaskErrorStats {
    val perIteration = iterationErrorStats.values.sortedBy { it.iteration }
    val totalReports = perIteration.sumOf { it.totalReports }
    val failedAgents: Set<String> = perIteration.flatMap { it.distinctAgentIds }.toSet()
    val countsByPhase: Map<ErrorPhase, Int> = ErrorPhase.entries.associateWith { phase ->
      perIteration.sumOf { it.countsByPhase[phase] ?: 0 }
    }.filterValues { it > 0 }
    val countsByCategory: Map<ErrorCategory, Int> = ErrorCategory.entries.associateWith { cat ->
      perIteration.sumOf { it.countsByCategory[cat] ?: 0 }
    }.filterValues { it > 0 }
    return TaskErrorStats(
      totalReports = totalReports,
      totalFailedAgents = failedAgents.size,
      countsByPhase = countsByPhase,
      countsByCategory = countsByCategory,
      perIteration = perIteration,
    )
  }

  // ---------------------------------------------------------------------------------------------
  // Validators (maximal logic — read-only, deterministic, non-blocking; throw to reject)
  // ---------------------------------------------------------------------------------------------

  override fun validateSubmitRound(submission: RoundSubmission) {
    // (1) Dominance: cancellation / accepted completion / terminal close the write path first.
    if (taskState == TaskState.CANCELLED) reject("TASK_CANCELLED", "Task was cancelled")
    if (completeRequested || taskState == TaskState.COMPLETING || taskState == TaskState.SUCCEEDED)
      reject("TASK_COMPLETED", "Task completion already accepted")
    if (taskState.isTerminal()) reject("TASK_COMPLETED", "Task already finished ($taskState)")
    if (!interactive) reject("NOT_INTERACTIVE", "Round submission is only valid for interactive tasks")

    // (2) Already-finalized replay path must win over the outstanding gate (idempotent retry after CAN).
    if (submission.round <= completedRounds)
      reject("ALREADY_FINALIZED", "Round ${submission.round} was already finalized (completedRounds=$completedRounds)")

    // (3) One-outstanding-round -> 409, unless this is an exact re-submit of the outstanding round
    //     (an idempotent network retry; identity is the round number + payload, not a Temporal
    //     updateId, so it holds even across continue-as-new).
    outstandingRound?.let { out ->
      val p = pendingRound
      val exactResubmit = p != null && submission.round == out &&
        p.path == submission.path && p.checksum == submission.checksum && p.useInit == submission.useInit
      if (!exactResubmit) reject("ROUND_IN_PROGRESS", "Round $out is still in progress")
      return // exact re-submit: accept, handler is a no-op
    }

    // (4) Strict ordering: the next legal round is completedRounds + 1.
    if (submission.round != completedRounds + 1)
      reject("OUT_OF_ORDER", "Expected round ${completedRounds + 1}, got ${submission.round}")

    // (5) useInit only on round 1.
    if (submission.useInit && submission.round != 1L)
      reject("USE_INIT_ONLY_ROUND_1", "useInit is valid only on round 1")

    // (6) Bounded cap.
    iterationCap?.let { if (submission.round > it) reject("EXCEEDS_ITERATION_COUNT", "round ${submission.round} exceeds cap $it") }

    // (7) Payload sanity.
    if (!submission.useInit && submission.path.isEmpty())
      reject("MISSING_PATH", "path is required when useInit=false")
  }

  override fun validateComplete(request: CompleteRequest) {
    if (!interactive) reject("NOT_INTERACTIVE", "Completion is only valid for interactive tasks")
    if (taskState == TaskState.CANCELLED) reject("TASK_CANCELLED", "Task was cancelled")
    if (taskState == TaskState.FAILED || taskState == TaskState.IDLE_DEADLINE_EXCEEDED)
      reject("TASK_COMPLETED", "Task already finished ($taskState)")
    // SUCCEEDED / COMPLETING / already-requested -> accept (idempotent no-op handler).
  }

  // A validator rejection surfaces to the client as a WorkflowUpdateException whose
  // ApplicationFailure.type is NOT preserved as `code` (Temporal wraps validator throwables), but
  // the message IS. So carry the code as a parseable "[CODE] ..." message prefix; DriverCore maps it.
  private fun reject(code: String, message: String): Nothing =
    throw ApplicationFailure.newNonRetryableFailure("[$code] $message", code)

  // ---------------------------------------------------------------------------------------------
  // Update handlers (trivial, non-blocking — never await)
  // ---------------------------------------------------------------------------------------------

  override fun submitRound(submission: RoundSubmission): RoundAck {
    // Exact re-submit of the outstanding round (validator allowed it): no-op, ack the current state.
    if (outstandingRound == submission.round && pendingRound != null) {
      return RoundAck(round = submission.round, completedRounds = completedRounds)
    }
    pendingRound = submission
    outstandingRound = submission.round
    return RoundAck(round = submission.round, completedRounds = completedRounds)
  }

  override fun complete(request: CompleteRequest): CompleteAck {
    completeRequested = true
    if (outstandingRound != null && !taskState.isTerminal()) taskState = TaskState.COMPLETING
    return CompleteAck(completedRounds = completedRounds)
  }

  // ---------------------------------------------------------------------------------------------
  // Deprecated signal/query shims (apply the same guards; signals cannot reject, so drop on failure)
  // ---------------------------------------------------------------------------------------------

  override fun submitRoundInput(input: RoundInput) {
    if (!interactive || taskState.isTerminal() || completeRequested || outstandingRound != null) return
    if (input.iteration != completedRounds + 1) return
    if (input.useInit && input.iteration != 1L) return
    iterationCap?.let { if (input.iteration > it) return }
    if (!input.useInit && input.path.isEmpty()) return
    pendingRound = RoundSubmission(input.iteration, input.path, input.checksum, input.useInit)
    outstandingRound = input.iteration
  }

  override fun completeTask() {
    if (!interactive) return
    completeRequested = true
    if (outstandingRound != null && !taskState.isTerminal()) taskState = TaskState.COMPLETING
  }

  override fun reportIterationProgress(progress: IterationProgress) {
    if (progress.iteration != this.progress.iteration) {
      log.debug("Dropping stale progress signal: expected iteration={}, got={}", this.progress.iteration, progress.iteration)
      return
    }
    if (progress.submissionsReceived < 0 || progress.submissionsExpected < 0 ||
      (progress.submissionsExpected > 0 && progress.submissionsReceived > progress.submissionsExpected)) {
      log.debug("Dropping invalid progress signal: submissionsReceived={}, submissionsExpected={}", progress.submissionsReceived, progress.submissionsExpected)
      return
    }
    this.progress = progress.copy(totalIterations = this.progress.totalIterations)
  }

  override fun reportIterationAborts(stats: IterationErrorStats) {
    iterationErrorStats[stats.iteration] = stats
  }

  // ---------------------------------------------------------------------------------------------
  // Execute — unified bounded/unbounded loop with drain + no-result + continue-as-new
  // ---------------------------------------------------------------------------------------------

  override fun execute(task: WorkflowTask): FederatedTaskResult? {
    // Capture validator-visible fields FIRST, before any suspension, so an update delivered on the
    // first workflow task validates against the real task shape.
    interactive = task.interactive
    iterationCap = task.iterationCount

    val taskId = Workflow.getInfo().workflowId
    val taskDir = Path.of(task.workDir, taskId)
    val tmpDir = taskDir.resolve("tmp")

    val restored = restoreFromRollover(task)
    if (!restored) {
      taskState = TaskState.STARTING
      progress = IterationProgress(0, task.iterationCount ?: 0, IterationPhase.INIT, 0, 0)
      completedRounds = 0
      currentState = if (task.interactive) null else getInitState(task, taskId, tmpDir)
    }

    try {
      while (true) {
        // --- the only continue-as-new boundary: no child in flight, drain handlers first ---
        Workflow.await { Workflow.isEveryHandlerFinished() }
        if (shouldContinueAsNew()) {
          Workflow.continueAsNew(task.copy(rollover = snapshot()))
          return null // superseded by continue-as-new; never observed
        }

        // --- graceful completion when nothing is pending ---
        if (completeRequested && pendingRound == null && outstandingRound == null) break

        // --- bound checks ---
        val cap = task.iterationCount
        if (!task.interactive) {
          if (completedRounds >= cap!!) break
        } else if (cap != null && completedRounds >= cap) {
          break
        }

        val round = completedRounds + 1

        // --- obtain this round's source state ---
        if (task.interactive) {
          awaitRoundInput(task) // consumes idle budget; may throw idle/round-timeout
          if (pendingRound == null) {
            // complete() arrived while waiting and no round is queued -> finish.
            if (completeRequested) break else continue
          }
          val input = pendingRound!!
          currentState = if (input.useInit) getInitState(task, taskId, tmpDir)
          else ArtifactReference(input.path, input.checksum)
        }
        // non-interactive: currentState is init (before loop) or the previous round's result.

        // --- run the round (child workflow unchanged) ---
        taskState = if (completeRequested) TaskState.COMPLETING else TaskState.RUNNING
        progress = progress.copy(
          iteration = round, phase = IterationPhase.PREPARE,
          submissionsReceived = 0, submissionsExpected = 0,
        )
        val result = runIteration(task, taskId, tmpDir, round)
        currentState = result.targetState
        completedRounds = round
        recentRounds[round] = result.targetState

        // --- durable manifest (interactive only; non-interactive stays a pure regression) ---
        if (task.interactive) {
          Workflow.newDetachedCancellationScope {
            val now = Workflow.currentTimeMillis()
            roundCatalog().writeRound(
              WriteRoundArgs(
                task.storage,
                RoundManifest(
                  taskId = taskId, round = round,
                  path = result.targetState.path, checksum = result.targetState.checksum,
                  finalizedAtEpochMs = now, expiresAtEpochMs = now + task.roundRetention.toMillis(),
                ),
              ),
            )
          }.run()
        }

        // --- clear the outstanding round (drain point) ---
        pendingRound = null
        outstandingRound = null
        if (completeRequested) break // in-flight round drained -> finish
      }
      return finishTask(task, taskId)
    } catch (c: CanceledFailure) {
      taskState = TaskState.CANCELLED
      throw c
    } catch (e: ApplicationFailure) {
      taskState = when (e.type) {
        IDLE_FAILURE_TYPE -> TaskState.IDLE_DEADLINE_EXCEEDED
        else -> TaskState.FAILED
      }
      throw e
    } catch (t: Throwable) {
      // Any other failure (e.g. child workflow failure) is a task failure.
      taskState = TaskState.FAILED
      throw t
    }
  }

  /** Runs one iteration via the (unchanged) child workflow, writing to the final task dir on the
   * last bounded round and to a per-iteration dir otherwise. */
  private fun runIteration(task: WorkflowTask, taskId: String, tmpDir: Path, round: Long): FederatedIterationResultRef {
    val iterationWorkDir = tmpDir.resolve("iterations").resolve(round.toString())
    val iterationWorkflow = Workflow.newChildWorkflowStub(
      FederatedIterationWorkflow::class.java,
      ChildWorkflowOptions.newBuilder()
        .setWorkflowExecutionTimeout(Duration.ofHours(24))
        .build(),
    )
    val taskDir = Path.of(task.workDir, taskId)
    val isLastBounded = task.iterationCount != null && round == task.iterationCount
    val targetDir = if (isLastBounded) taskDir else iterationWorkDir
    val targetPath = targetDir.resolve("result.state")
    val computation = WorkflowComputation(
      engine = task.engine,
      workDir = iterationWorkDir.toString(),
      serverPlan = task.serverPlan,
      agentPlan = task.agentPlan,
      sourceState = currentState!!,
      policy = task.policy,
    )
    val result = iterationWorkflow.execute(
      WorkflowIteration(
        taskId = taskId,
        iterationNumber = round,
        population = task.population,
        computation = computation,
        storage = task.storage,
        targetState = targetPath.toString(),
        accessTtl = task.accessTtl,
      ),
    )
    return FederatedIterationResultRef(result.targetState)
  }

  private data class FederatedIterationResultRef(val targetState: ArtifactReference)

  // ---------------------------------------------------------------------------------------------
  // Idle-budget wait (deterministic; counts only time genuinely spent waiting for input)
  // ---------------------------------------------------------------------------------------------

  private fun awaitRoundInput(task: WorkflowTask) {
    taskState = TaskState.WAITING_FOR_ROUND_INPUT
    while (true) {
      // Check the accepted slots first: never drop an already-accepted round/completion.
      if (pendingRound != null || completeRequested) return

      val idleMs = task.idleDeadline?.toMillis()
      if (idleMs != null) {
        val remaining = (idleMs - accumulatedIdleMillis).coerceAtLeast(0)
        if (remaining <= 0) throwIdle()
        val start = Workflow.currentTimeMillis()
        Workflow.await(Duration.ofMillis(remaining)) { pendingRound != null || completeRequested }
        accumulatedIdleMillis += (Workflow.currentTimeMillis() - start)
        // Re-check accepted slots BEFORE deciding exhaustion, so a round accepted at the deadline wins.
        if (pendingRound != null || completeRequested) return
        if (accumulatedIdleMillis >= idleMs) throwIdle()
        // else: not yet exhausted (spurious wake) — loop and re-arm.
      } else {
        // No idle deadline: preserve today's per-round timeout semantics exactly.
        val start = Workflow.currentTimeMillis()
        val satisfied = Workflow.await(task.roundInputTimeout) { pendingRound != null || completeRequested }
        accumulatedIdleMillis += (Workflow.currentTimeMillis() - start)
        if (pendingRound != null || completeRequested) return
        if (!satisfied) {
          throw ApplicationFailure.newFailure(
            "Timed out waiting for the round input of round ${completedRounds + 1} after ${task.roundInputTimeout}",
            ROUND_TIMEOUT_FAILURE_TYPE,
          )
        }
      }
    }
  }

  private fun throwIdle(): Nothing {
    taskState = TaskState.IDLE_DEADLINE_EXCEEDED
    throw ApplicationFailure.newFailure(
      "Idle deadline exceeded after ${accumulatedIdleMillis}ms",
      IDLE_FAILURE_TYPE,
    )
  }

  // ---------------------------------------------------------------------------------------------
  // Finish (no-result completion supported; durable writes protected from late cancellation)
  // ---------------------------------------------------------------------------------------------

  private fun finishTask(task: WorkflowTask, taskId: String): FederatedTaskResult? {
    val resultState = currentState
    if (task.interactive) {
      Workflow.newDetachedCancellationScope {
        val now = Workflow.currentTimeMillis()
        roundCatalog().writeFinal(
          WriteFinalArgs(
            task.storage,
            FinalManifest(
              taskId = taskId, targetState = resultState,
              completedRounds = completedRounds, finalizedAtEpochMs = now,
            ),
          ),
        )
      }.run()
    }
    taskState = TaskState.SUCCEEDED
    if (resultState == null) return null // completed before the first round -> no-result success
    return FederatedTaskResult(targetState = resultState, storage = task.storage)
  }

  // ---------------------------------------------------------------------------------------------
  // Continue-as-new
  // ---------------------------------------------------------------------------------------------

  private fun shouldContinueAsNew(): Boolean =
    Workflow.getInfo().isContinueAsNewSuggested ||
      Workflow.getInfo().historyLength > CONTINUE_AS_NEW_HISTORY_THRESHOLD

  private fun snapshot(): RolloverState = RolloverState(
    completedRounds = completedRounds,
    currentState = currentState,
    taskState = taskState,
    accumulatedIdleMillis = accumulatedIdleMillis,
    completeRequested = completeRequested,
    pendingRound = pendingRound,
    outstandingRound = outstandingRound,
    errorStats = iterationErrorStats.values.sortedBy { it.iteration },
    progress = progress,
  )

  private fun restoreFromRollover(task: WorkflowTask): Boolean {
    val r = task.rollover ?: return false
    completedRounds = r.completedRounds
    currentState = r.currentState
    taskState = r.taskState
    accumulatedIdleMillis = r.accumulatedIdleMillis
    completeRequested = r.completeRequested
    pendingRound = r.pendingRound
    outstandingRound = r.outstandingRound
    iterationErrorStats.clear()
    r.errorStats.forEach { iterationErrorStats[it.iteration] = it }
    progress = r.progress
    return true
  }

  private fun getInitState(task: WorkflowTask, taskId: String, tmpDir: Path): ArtifactReference {
    val sourceState = task.sourceState
    if (sourceState != null) {
      log.info("Init state will be used from task spec: task=$taskId, path=${sourceState.path}")
      return sourceState
    }

    log.info("Init state will be computed from plan: task=$taskId")
    val result = executor().init(
      InitArgs(
        taskId = taskId,
        storage = task.storage,
        engine = task.engine,
        plan = task.serverPlan,
        agentPlan = task.agentPlan,
        serverState = tmpDir.resolve("init.state").toString(),
      ),
    )

    log.debug("Init phase completed: {}", result.serverState)
    return result.serverState
  }
}
