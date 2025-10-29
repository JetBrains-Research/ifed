package org.jetbrains.ifed.driver.core

import io.temporal.common.SearchAttributes
import io.temporal.workflow.ChildWorkflowOptions
import io.temporal.workflow.Workflow
import org.jetbrains.ifed.driver.api.*

class FederatedTaskWorkflowImpl : FederatedTaskWorkflow {
    companion object {
        // todo: use logging
        private val log = Workflow.getLogger(FederatedTaskWorkflowImpl::class.java)
    }

    override fun execute(task: FederatedTask): FederatedTaskResult {
        var currentCheckpoint = task.computation.sourceCheckpoint
        val taskId = Workflow.getInfo().workflowId
        for (i in 1..task.iterationCount) {
            val tempDir = "${task.computation.workDir}/${taskId}/$i"
            val iterationWorkflow = createIterationWorkflow()
            val targetPath =
                if (i == task.iterationCount) task.computation.targetCheckpoint.path
                else "$tempDir/checkpoint"
            val iterationComputation = task.computation.copy(
                sourceCheckpoint = currentCheckpoint,
                targetCheckpoint = task.computation.targetCheckpoint.copy(path = targetPath),
                workDir = tempDir,
            )
            val iterationResult = iterationWorkflow.execute(
                FederatedIteration(
                    taskId = taskId,
                    iterationNumber = i,
                    population = task.population,
                    computation = iterationComputation,
                    storage = task.storage,
                )
            )

            currentCheckpoint = iterationResult.targetCheckpoint
        }

        return FederatedTaskResult(targetCheckpoint = currentCheckpoint)
    }

    private fun createIterationWorkflow() = Workflow.newChildWorkflowStub(
        FederatedIterationWorkflow::class.java,
        ChildWorkflowOptions.newBuilder()
            //.setTaskQueue(Constants.DRIVER_TASK_QUEUE)
            .setTypedSearchAttributes(
                SearchAttributes.newBuilder()
                    .set(SearchAttrs.ITERATION_ASSIGNABLE, true)
                    .build()
            )
            .build()
    )
}