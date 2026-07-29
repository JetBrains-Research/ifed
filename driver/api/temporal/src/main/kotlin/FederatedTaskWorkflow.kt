package org.jetbrains.ifed.driver.api.temporal

import io.temporal.workflow.QueryMethod
import io.temporal.workflow.SignalMethod
import io.temporal.workflow.WorkflowInterface
import io.temporal.workflow.WorkflowMethod
import org.jetbrains.ifed.assigner.api.http.IterationErrorStats
import org.jetbrains.ifed.assigner.api.http.TaskErrorStats
import org.jetbrains.ifed.driver.api.http.FederatedIterationSpec
import org.jetbrains.ifed.driver.api.http.FederatedIterationStatus
import org.jetbrains.ifed.driver.api.http.FederatedTaskResult
import org.jetbrains.ifed.driver.api.http.IterationCursor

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

  @SignalMethod
  fun requestIteration(spec: FederatedIterationSpec)

  @SignalMethod
  fun cancelIteration(iterationNumber: Long)

  @QueryMethod
  fun getIterationCursor(): IterationCursor

  @QueryMethod
  fun getIterationHistory(from: Long, limit: Int): List<FederatedIterationStatus>
}
