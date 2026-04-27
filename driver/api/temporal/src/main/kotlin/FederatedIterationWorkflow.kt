package org.jetbrains.ifed.driver.api.temporal

import io.temporal.workflow.QueryMethod
import io.temporal.workflow.SignalMethod
import io.temporal.workflow.WorkflowInterface
import io.temporal.workflow.WorkflowMethod
import org.jetbrains.ifed.assigner.api.http.AgentAbort
import org.jetbrains.ifed.assigner.api.http.AgentProposal
import org.jetbrains.ifed.assigner.api.http.AgentProposalUpload
import org.jetbrains.ifed.assigner.api.http.AgentSubmission
import org.jetbrains.ifed.assigner.api.http.AgentTask
import org.jetbrains.ifed.assigner.api.http.IterationErrorStats
import org.jetbrains.ifed.driver.api.http.FederatedIterationResult

@WorkflowInterface
interface FederatedIterationWorkflow {
  @WorkflowMethod
  fun execute(iteration: WorkflowIteration): FederatedIterationResult

  @SignalMethod
  fun submit(submission: AgentSubmission)

  @SignalMethod
  fun propose(proposal: AgentProposal)

  @SignalMethod
  fun abort(abort: AgentAbort)

  @QueryMethod
  fun agentTask(): AgentTask

  @QueryMethod
  fun getApproval(agentId: String): AgentProposalUpload

  @QueryMethod
  fun getAbortStats(): IterationErrorStats
}
