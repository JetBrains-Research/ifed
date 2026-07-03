package org.jetbrains.ifed.driver.api.temporal

import io.temporal.workflow.QueryMethod
import io.temporal.workflow.SignalMethod
import io.temporal.workflow.WorkflowInterface
import io.temporal.workflow.WorkflowMethod
import org.jetbrains.ifed.assigner.api.http.IterationErrorStats
import org.jetbrains.ifed.assigner.api.http.TaskErrorStats
import org.jetbrains.ifed.driver.api.http.FederatedTaskResult

@WorkflowInterface
interface FederatedTaskWorkflow {
  @WorkflowMethod
  fun execute(task: WorkflowTask): FederatedTaskResult

  @QueryMethod
  fun getProgress(): IterationProgress

  @SignalMethod
  fun reportIterationProgress(progress: IterationProgress)

  @QueryMethod
  fun getErrorStats(): TaskErrorStats

  @SignalMethod
  fun reportIterationAborts(stats: IterationErrorStats)

  /** Interactive tasks: the client submits the input for one iteration. */
  @SignalMethod
  fun submitRoundInput(input: RoundInput)

  /** Interactive tasks: no more round inputs are coming — finish with the
   * last iteration's state. */
  @SignalMethod
  fun completeTask()

  /** Interactive tasks: the finalized result of one iteration, if ready. */
  @QueryMethod
  fun getRound(iteration: Long): RoundResultInfo
}
