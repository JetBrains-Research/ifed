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
        val iterationSearchAttrs = SearchAttributes.newBuilder()
            .set(SearchAttrs.POPULATION, task.population.name)
            .build()
        val iterationOptions = ChildWorkflowOptions.newBuilder().setTypedSearchAttributes(iterationSearchAttrs).build()
        for (i in 1..task.iterationCount) {
            val iterationWorkDir = "${task.computation.workDir}/${taskId}/$i"
            val iterationWorkflow = Workflow.newChildWorkflowStub(
                FederatedIterationWorkflow::class.java,
                iterationOptions
            )
            val targetPath =
                if (i == task.iterationCount) task.computation.targetCheckpoint.path
                else "$iterationWorkDir/checkpoint"
            val iterationComputation = task.computation.copy(
                sourceCheckpoint = currentCheckpoint,
                targetCheckpoint = task.computation.targetCheckpoint.copy(path = targetPath),
                workDir = iterationWorkDir,
            )

            val iterationResult = iterationWorkflow.execute(
                FederatedIteration(
                    taskId = taskId,
                    iterationNumber = i,
                    population = task.population,
                    computation = iterationComputation,
                )
            )

            currentCheckpoint = iterationResult.targetCheckpoint
        }

        return FederatedTaskResult(targetCheckpoint = currentCheckpoint)
    }
}