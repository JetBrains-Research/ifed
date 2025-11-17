package org.jetbrains.ifed.driver.core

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
      val iterationWorkDir = "${task.computation.workDir}/${taskId}/$i"
      val iterationWorkflow = Workflow.newChildWorkflowStub(FederatedIterationWorkflow::class.java)
      val targetPath =
        if (i == task.iterationCount) task.computation.targetCheckpoint
        else "$iterationWorkDir/result.ckpt"
      val iterationComputation = task.computation.copy(
        sourceCheckpoint = currentCheckpoint,
        targetCheckpoint = targetPath,
        workDir = iterationWorkDir,
      )

      log.info("Executing iteration $i of task $taskId")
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
}
