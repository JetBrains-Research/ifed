package org.jetbrains.ifed.driver.api.temporal

import io.temporal.workflow.QueryMethod
import io.temporal.workflow.SignalMethod
import io.temporal.workflow.WorkflowInterface
import io.temporal.workflow.WorkflowMethod
import org.jetbrains.ifed.assigner.api.http.AgentProposal
import org.jetbrains.ifed.assigner.api.http.AgentProposalApproval
import org.jetbrains.ifed.assigner.api.http.AgentSubmission
import org.jetbrains.ifed.assigner.api.http.AgentTask
import org.jetbrains.ifed.driver.api.http.FederatedIteration
import org.jetbrains.ifed.driver.api.http.FederatedIterationResult

@WorkflowInterface
interface FederatedIterationWorkflow {
  @WorkflowMethod
  fun execute(iteration: FederatedIteration): FederatedIterationResult

  @SignalMethod
  fun submit(submission: AgentSubmission)

  @SignalMethod
  fun propose(proposal: AgentProposal)

  @QueryMethod
  fun agentTask(agentId: String): AgentTask

  @QueryMethod
  fun getApproval(agentId: String): AgentProposalApproval
}
