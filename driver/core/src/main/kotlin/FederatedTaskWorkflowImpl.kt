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
import java.nio.file.Path
import java.time.Duration

class FederatedTaskWorkflowImpl : FederatedTaskWorkflow {
  companion object {
    private val log = Workflow.getLogger(FederatedTaskWorkflowImpl::class.java)
  }

  override fun execute(task: FederatedTask): FederatedTaskResult {
    // Storage should be set by the server at this point
    requireNotNull(task.storage) { "Storage must be configured by the server" }

    val taskId = Workflow.getInfo().workflowId
    val taskDir = Path.of(task.computation.workDir, taskId)
    val tmpDir = taskDir.resolve("tmp")
    var currentState = getInitState(task, taskId, tmpDir)
    log.info("Task execution: task=$taskId")
    for (i in 1..task.iterationCount) {
      log.info("Iteration start: index=$i, task=$taskId")
      val iterationWorkDir = tmpDir.resolve("iterations").resolve(i.toString())
      val iterationWorkflow = Workflow.newChildWorkflowStub(
        FederatedIterationWorkflow::class.java,
        ChildWorkflowOptions.newBuilder()
          .setWorkflowExecutionTimeout(Duration.ofHours(24))
          .build()
      )
      val targetDir = if (i == task.iterationCount) taskDir else iterationWorkDir
      val targetPath = targetDir.resolve("result.state")
      val iterationComputation = task.computation.copy(
        sourceState = currentState,
        targetState = targetPath.toString(),
        agentPlan = task.computation.agentPlan,
        workDir = iterationWorkDir.toString(),
      )

      val iterationResult = iterationWorkflow.execute(
        FederatedIteration(
          taskId = taskId,
          iterationNumber = i,
          population = task.population,
          computation = iterationComputation,
          storage = task.storage!!,  // Already checked non-null above
        )
      )

      currentState = iterationResult.targetState
      log.info("Iteration completed: index=$i, task=$taskId")
    }

    // todo: cleanup temp after finish
    log.info("Task completed: task=$taskId")
    return FederatedTaskResult(targetState = currentState)
  }

  private fun getInitState(task: FederatedTask, taskId: String, tmpDir: Path): ArtifactReference {
    if (task.computation.sourceState.path.isNotEmpty()) {
      log.info("Init state will be used from task spec: task=$taskId, path=${task.computation.sourceState.path}")
      return task.computation.sourceState
    }

    log.info("Init state will be computed from plan: task=$taskId")
    val result = executor().init(
      InitArgs(
        taskId = taskId,
        storage = task.storage!!,  // Already checked non-null in execute()
        engine = task.computation.engine,
        plan = task.computation.serverPlan,
        serverState = tmpDir.resolve("init.state").toString(),
      )
    )

    log.debug("Init phase completed: {}", result.serverState)
    return result.serverState
  }
}
