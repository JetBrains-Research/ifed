package org.jetbrains.ifed.agent.core

import kotlinx.coroutines.delay
import kotlinx.io.bytestring.ByteString
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.assigner.api.http.*
import org.jetbrains.ifed.assigner.client.AssignerClient
import org.jetbrains.ifed.population.Version
import org.slf4j.Logger
import org.slf4j.LoggerFactory.getLogger
import java.nio.file.Path

data class AgentContext(
  val population: String,
  val version: Version,
)

interface TaskExecutor {
  suspend fun execute(task: AgentTask): Path
}

data class TaskEvent(
  val taskId: String,
  val iterationNumber: Long,
)

interface TaskHistory {
  suspend fun append(event: TaskEvent)
  suspend fun getIterationNumber(taskId: String): Long
}

interface DatasetReader {
  suspend fun count(): Long
}

interface DatasetReaderFactory {
  fun open(dataset: String): DatasetReader
}

data class TaskExecutionResult(
  val task: AgentTask,
  val path: Path,
  val content: ByteString,
)

data class TaskReviewedResult(
  val task: AgentTask,
  val upload: AgentProposalUpload?,
  val path: Path,
  val content: ByteString,
)

data class TaskSubmittedResult(
  val task: AgentTask,
)

class WorkLoop(
  private val ctx: AgentContext,
  private val assigner: AssignerClient,
  private val executor: TaskExecutor,
  private val history: TaskHistory,
  private val datasets: DatasetReaderFactory,
) {
  companion object {
    val log: Logger = getLogger(WorkLoop::class.java)
  }

  suspend fun run() {
    while (true) {
      val assignment = assigner.assign(AgentTaskRequest(ctx.population, ctx.version))
      if (assignment.tasks.isEmpty()) {
        delay(assignment.delay.seconds * 1000)
        continue
      }

      assignment.tasks
        .filter { filterByPolicy(it) }
        .map { executeTask(it) } // todo: in parallel
        .map { proposeResult(it) }
        .mapNotNull { uploadResult(it) }
        .forEach { updateHistory(it) }
    }
  }

  private suspend fun filterByPolicy(task: AgentTask): Boolean {
    if (task.policy.dataAvailability != null) {
      val policy = task.policy.dataAvailability!!
      val actualCount = datasets.open(policy.datasetUri).count()
      if (actualCount < policy.minCount) {
        log.debug(
          "Skipping task ${task.taskId} due to dataAvailability policy: " +
            "minCount=${policy.minCount}, actualCount=$actualCount"
        )

        return false
      }
    }

    if (task.policy.assignSeparation != null) {
      val policy = task.policy.assignSeparation!!
      val lastIterationNumber = history.getIterationNumber(task.taskId)
      if (lastIterationNumber + policy.iterationDelta >= task.iterationNumber) {
        log.debug(
          "Skipping task ${task.taskId} due to assignSeparation policy: " +
            "iterationDelta=${policy.iterationDelta}, " +
            "lastIterationNumber=${lastIterationNumber}, " +
            "currentIterationNumber=${task.iterationNumber}"
        )

        return false
      }
    }

    return true
  }

  private suspend fun executeTask(task: AgentTask): TaskExecutionResult {
    val resultPath = executor.execute(task)
    val content = ByteString(resultPath.toFile().readBytes())
    return TaskExecutionResult(task, resultPath, content)
  }

  private suspend fun proposeResult(proposedResult: TaskExecutionResult): TaskReviewedResult {
    val decision = assigner.propose(
      AgentProposal(
        agentId = proposedResult.task.agentId,
        iterationId = proposedResult.task.iterationId,
        sizeMb = proposedResult.content.size.toLong() / 1024 / 1024
      )
    )

    return TaskReviewedResult(proposedResult.task, decision.upload, proposedResult.path, proposedResult.content)
  }

  private suspend fun uploadResult(reviewedResult: TaskReviewedResult): TaskSubmittedResult? {
    try {
      reviewedResult.upload ?: return null
      val storage = createArtifactStorage(reviewedResult.upload.storage)
      val uploaded = storage.write(reviewedResult.upload.checkpoint, reviewedResult.content)
      val submissionOk = assigner.submit(
        AgentSubmission(
          agentId = reviewedResult.task.agentId,
          iterationId = reviewedResult.task.iterationId,
          checksum = uploaded.checksum,
        )
      )

      return if (submissionOk) TaskSubmittedResult(reviewedResult.task) else null
    } finally {
      reviewedResult.path.toFile().delete()
    }
  }

  private suspend fun updateHistory(result: TaskSubmittedResult) {
    history.append(TaskEvent(result.task.taskId, result.task.iterationNumber))
  }
}
