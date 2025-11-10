package org.jetbrains.ifed.driver.api

import io.temporal.workflow.WorkflowInterface
import io.temporal.workflow.WorkflowMethod

@WorkflowInterface
interface FederatedTaskWorkflow {
    @WorkflowMethod
    fun execute(task: FederatedTask): FederatedTaskResult
}