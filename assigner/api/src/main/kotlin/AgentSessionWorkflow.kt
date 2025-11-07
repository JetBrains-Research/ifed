package org.jetbrains.ifed.assigner.api

import io.temporal.workflow.QueryMethod
import io.temporal.workflow.SignalMethod
import io.temporal.workflow.WorkflowInterface
import io.temporal.workflow.WorkflowMethod

// Agent <-> Assigner interface
@WorkflowInterface
interface AgentSessionWorkflow {
    @WorkflowMethod
    fun execute(context: AgentSessionContext): AgentSessionResult

    @SignalMethod
    fun assign(assignment: AgentAssignment)

    @SignalMethod
    fun submit(submission: AgentTaskSubmission)

    @QueryMethod
    fun getTasks(selector: AgentSessionTaskSelector): AgentTasks
}