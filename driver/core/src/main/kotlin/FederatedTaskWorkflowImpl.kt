package org.jetbrains.ifed.driver.core

import io.temporal.workflow.ChildWorkflowOptions
import io.temporal.workflow.Workflow
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.driver.api.http.FederatedIteration
import org.jetbrains.ifed.driver.api.http.FederatedTask
import org.jetbrains.ifed.driver.api.http.FederatedTaskResult
import org.jetbrains.ifed.driver.api.temporal.FederatedIterationWorkflow
import org.jetbrains.ifed.driver.api.temporal.FederatedTaskWorkflow
import org.jetbrains.ifed.executor.api.InitArgs
import java.time.Duration

class FederatedTaskWorkflowImpl : FederatedTaskWorkflow {
  companion object {
    private val log = Workflow.getLogger(FederatedTaskWorkflowImpl::class.java)
  }

  override fun execute(task: FederatedTask): FederatedTaskResult {
    val taskId = Workflow.getInfo().workflowId
    var currentState = getInitState(task, taskId)
    log.info("Task execution: task=$taskId")
    for (i in 1..task.iterationCount) {
      log.info("Iteration execution: index=$i, task=$taskId")
      val iterationWorkDir = "${task.computation.workDir}/${taskId}/$i"
      val iterationWorkflow = Workflow.newChildWorkflowStub(
        FederatedIterationWorkflow::class.java,
        ChildWorkflowOptions.newBuilder()
          .setWorkflowExecutionTimeout(Duration.ofHours(24))
          .build()
      )
      val targetPath =
        if (i == task.iterationCount) task.computation.targetState
        else "$iterationWorkDir/result.ckpt"
      val iterationComputation = task.computation.copy(
        sourceState = currentState,
        targetState = targetPath,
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

      currentState = iterationResult.targetState
      log.info("Iteration completed: index=$i, task=$taskId")
    }

    log.info("Task completed: task=$taskId")
    return FederatedTaskResult(targetState = currentState, storage = task.storage)
  }

  private fun getInitState(task: FederatedTask, taskId: String): ArtifactReference {
    if (task.computation.sourceState.path.isNotEmpty()) {
      log.info("Init state will be used from task spec: task=$taskId, path=${task.computation.sourceState.path}")
      return task.computation.sourceState
    }

    log.info("Init state will be computed from plan: task=$taskId")
    val result = executor().init(
      InitArgs(
        taskId = taskId,
        storage = task.storage,
        engine = task.computation.engine,
        plan = task.computation.serverPlan,
        serverState = "${task.computation.workDir}/init.state",
      )
    )

    log.debug("Init phase completed: {}", result.serverState)
    return result.serverState
  }
}
