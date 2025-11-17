package org.jetbrains.ifed.driver.api

import io.temporal.workflow.QueryMethod
import io.temporal.workflow.SignalMethod
import io.temporal.workflow.WorkflowInterface
import io.temporal.workflow.WorkflowMethod

@WorkflowInterface
interface FederatedIterationWorkflow {
  @WorkflowMethod
  fun execute(spec: FederatedIteration): FederatedIterationResult

  @SignalMethod
  fun submitAgent(submission: AgentSubmission)

  @QueryMethod
  fun describe(): FederatedIteration
}
