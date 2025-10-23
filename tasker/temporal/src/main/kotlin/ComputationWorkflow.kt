package org.jetbrains.ifed.tasker.temporal

import io.temporal.workflow.QueryMethod
import io.temporal.workflow.WorkflowInterface
import io.temporal.workflow.WorkflowMethod
import org.jetbrains.ifed.tasker.api.proto.Task
import org.jetbrains.ifed.tasker.api.proto.TaskStatus

// todo: place with impl, the same for activity
// Workflow interface - defines the orchestration
@WorkflowInterface
interface ComputationWorkflow {
    @WorkflowMethod
    fun execute(task: Task): TaskStatus // todo: rename to ComputationStatus, etc

    /*@SignalMethod
    fun requestAssignment(request: AssignmentRequest): AssignmentResult
    */
    @QueryMethod
    fun status(): TaskStatus
}