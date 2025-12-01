package org.jetbrains.ifed.driver.api.temporal

import io.temporal.workflow.QueryMethod
import io.temporal.workflow.SignalMethod
import io.temporal.workflow.WorkflowInterface
import io.temporal.workflow.WorkflowMethod
import org.jetbrains.ifed.assigner.api.http.AgentTask
import org.jetbrains.ifed.driver.api.http.FederatedIteration
import org.jetbrains.ifed.driver.api.http.FederatedIterationResult

@WorkflowInterface
interface FederatedIterationWorkflow {
  @WorkflowMethod
  fun execute(iteration: FederatedIteration): FederatedIterationResult

  @SignalMethod
  fun submitAgent(submission: AgentSubmission)

  @QueryMethod
  fun agentTask(agentId: String): AgentTask
}
