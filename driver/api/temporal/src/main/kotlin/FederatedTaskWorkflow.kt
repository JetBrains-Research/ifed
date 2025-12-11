package org.jetbrains.ifed.driver.api.temporal

import io.temporal.workflow.WorkflowInterface
import io.temporal.workflow.WorkflowMethod
import org.jetbrains.ifed.driver.api.http.FederatedTask
import org.jetbrains.ifed.driver.api.http.FederatedTaskResult

@WorkflowInterface
interface FederatedTaskWorkflow {
  @WorkflowMethod
  fun execute(task: FederatedTask): FederatedTaskResult
}
