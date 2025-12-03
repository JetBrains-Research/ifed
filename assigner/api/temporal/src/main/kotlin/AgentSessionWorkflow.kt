package org.jetbrains.ifed.assigner.api.temporal

import io.temporal.workflow.QueryMethod
import io.temporal.workflow.SignalMethod
import io.temporal.workflow.WorkflowInterface
import io.temporal.workflow.WorkflowMethod
import org.jetbrains.ifed.assigner.api.http.*

// Agent <-> Assigner interface
@WorkflowInterface
interface AgentSessionWorkflow {
  @WorkflowMethod
  fun execute(context: AgentSessionContext): AgentSessionResult

  @SignalMethod
  fun assign(assignment: AgentAssignmentFcp)

  @SignalMethod
  fun submit(submission: TaskSubmission)

  @QueryMethod
  fun getTasks(selector: AgentSessionTaskSelector): AgentTasks
}
