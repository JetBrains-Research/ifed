package org.jetbrains.ifed.driver.api.temporal

import io.temporal.workflow.QueryMethod
import io.temporal.workflow.SignalMethod
import io.temporal.workflow.WorkflowInterface
import io.temporal.workflow.WorkflowMethod
import org.jetbrains.ifed.driver.api.http.FederatedTaskResult

@WorkflowInterface
interface FederatedTaskWorkflow {
  @WorkflowMethod
  fun execute(task: WorkflowTask): FederatedTaskResult

  @QueryMethod
  fun getProgress(): IterationProgress

  @SignalMethod
  fun reportIterationProgress(progress: IterationProgress)
}
