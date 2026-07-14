package org.jetbrains.ifed.driver.api.temporal

import io.temporal.workflow.QueryMethod
import io.temporal.workflow.SignalMethod
import io.temporal.workflow.UpdateMethod
import io.temporal.workflow.UpdateValidatorMethod
import io.temporal.workflow.WorkflowInterface
import io.temporal.workflow.WorkflowMethod
import org.jetbrains.ifed.assigner.api.http.IterationErrorStats
import org.jetbrains.ifed.assigner.api.http.TaskErrorStats
import org.jetbrains.ifed.driver.api.http.FederatedTaskResult
import org.jetbrains.ifed.driver.api.http.TaskState

@WorkflowInterface
interface FederatedTaskWorkflow {
  /** Nullable result: a completion before the first round finishes successfully with no state. */
  @WorkflowMethod
  fun execute(task: WorkflowTask): FederatedTaskResult?

  @QueryMethod
  fun getProgress(): IterationProgress

  @SignalMethod
  fun reportIterationProgress(progress: IterationProgress)

  @QueryMethod
  fun getErrorStats(): TaskErrorStats

  @SignalMethod
  fun reportIterationAborts(stats: IterationErrorStats)

  /** Explicit lifecycle state of the task. */
  @QueryMethod
  fun getTaskState(): TaskState

  /** Interactive tasks: acknowledged submission of one round's input. Rejected (validator)
   * when a round is already in progress, out of order, already finalized, or the task is closing. */
  @UpdateMethod(name = "submitRound")
  fun submitRound(submission: RoundSubmission): RoundAck

  @UpdateValidatorMethod(updateName = "submitRound")
  fun validateSubmitRound(submission: RoundSubmission)

  /** Interactive tasks: acknowledged completion. Idempotent; drains an in-flight round first;
   * a completion before the first round finishes with no result. */
  @UpdateMethod(name = "complete")
  fun complete(request: CompleteRequest): CompleteAck

  @UpdateValidatorMethod(updateName = "complete")
  fun validateComplete(request: CompleteRequest)

  // ---- Deprecated wire-compat shims: kept so the current SDK's generated stub still links and
  //      older clients can still drive tasks. They funnel into the same guard fields as the updates.
  //      NOTE: rolling a new worker over pre-rewrite in-flight histories is not replay-compatible;
  //      drain the driver task queue before deploying (see FederatedTaskWorkflowImpl).

  @Deprecated("Use the submitRound update")
  @SignalMethod
  fun submitRoundInput(input: RoundInput)

  @Deprecated("Use the complete update")
  @SignalMethod
  fun completeTask()

  @Deprecated("Use DriverCore.getRound, which reads the durable round manifest")
  @QueryMethod
  fun getRound(iteration: Long): RoundResultInfo
}
