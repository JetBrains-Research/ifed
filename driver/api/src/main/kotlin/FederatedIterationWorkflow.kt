package org.jetbrains.ifed.driver.api

import io.temporal.workflow.QueryMethod
import io.temporal.workflow.SignalMethod
import io.temporal.workflow.WorkflowInterface
import io.temporal.workflow.WorkflowMethod

@WorkflowInterface
interface FederatedIterationWorkflow {
  @WorkflowMethod
  fun execute(iteration: FederatedIteration): FederatedIterationResult

  @SignalMethod
  fun submitAgent(submission: AgentSubmission)

  @QueryMethod
  fun agentTask(agentId: String): AgentTask
}
