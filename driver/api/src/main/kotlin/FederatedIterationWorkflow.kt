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
    fun assignAgent(assignment: RemoteAgentAssignment)

    @SignalMethod
    fun submitAgent(submission: RemoteAgentSubmission)

    @QueryMethod
    fun getAssignment(agent: RemoteAgent): FederatedIterationAssignment
}