package org.jetbrains.ifed.driver.core

import io.temporal.workflow.Workflow
import org.jetbrains.ifed.driver.api.http.FederatedIteration
import org.jetbrains.ifed.driver.api.http.FederatedTask
import org.jetbrains.ifed.driver.api.http.FederatedTaskResult
import org.jetbrains.ifed.driver.api.temporal.FederatedIterationWorkflow
import org.jetbrains.ifed.driver.api.temporal.FederatedTaskWorkflow

class FederatedTaskWorkflowImpl : FederatedTaskWorkflow {
  companion object {
    private val log = Workflow.getLogger(FederatedTaskWorkflowImpl::class.java)
  }

  override fun execute(task: FederatedTask): FederatedTaskResult {
    var currentCheckpoint = task.computation.sourceCheckpoint
    val taskId = Workflow.getInfo().workflowId
    log.info("Executing task $taskId")
    for (i in 1..task.iterationCount) {
      log.info("Executing iteration $i of task $taskId")
      val iterationWorkDir = "${task.computation.workDir}/${taskId}/$i"
      val iterationWorkflow = Workflow.newChildWorkflowStub(FederatedIterationWorkflow::class.java)
      val targetPath =
        if (i == task.iterationCount) task.computation.targetCheckpoint
        else "$iterationWorkDir/result.ckpt"
      val iterationComputation = task.computation.copy(
        sourceCheckpoint = currentCheckpoint,
        targetCheckpoint = targetPath,
        agentPlan = task.computation.agentPlan,
        workDir = iterationWorkDir,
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
      log.info("Iteration $i of task $taskId completed")
    }

    log.info("Task $taskId completed")
    return FederatedTaskResult(targetCheckpoint = currentCheckpoint, storage = task.storage)
  }
}
