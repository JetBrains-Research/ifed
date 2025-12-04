package org.jetbrains.ifed.agent.core

import kotlinx.coroutines.*
import kotlinx.coroutines.selects.select
import kotlinx.io.bytestring.ByteString
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.assigner.api.http.*
import org.jetbrains.ifed.assigner.client.AssignerClient
import org.jetbrains.ifed.dataset.api.DatasetStorage
import org.jetbrains.ifed.population.Version
import org.slf4j.Logger
import org.slf4j.LoggerFactory.getLogger
import java.nio.file.Path
import java.time.Duration
import kotlin.coroutines.cancellation.CancellationException

data class AgentRuntimeV2Context(
  val population: String,
  val version: Version,
  val workDir: Path,
  val retryDelay: Duration,
)

private data class TaskExecutionResult(
  val task: AgentTask,
  val path: Path,
  val content: ByteString,
)

private data class TaskReviewedResult(
  val task: AgentTask,
  val upload: AgentProposalUpload?,
  val path: Path,
  val content: ByteString,
)

private data class TaskSubmittedResult(
  val task: AgentTask,
)

class AgentRuntimeV2(
  private val ctx: AgentRuntimeV2Context,
  private val assigner: AssignerClient,
  private val executor: TaskExecutor,
  private val history: TaskHistory,
  private val datasets: DatasetStorage,
  private val supervisor: SystemSupervisor,
) : AgentRuntime {
  companion object {
    val log: Logger = getLogger(AgentRuntimeV2::class.java)
  }

  private lateinit var job: Job

  override suspend fun start() {
    log.info("Starting agent round loop with context: {}", ctx)
    job = coroutineScope {
      launch {
        while (currentCoroutineContext().isActive) {
          try {
            ctx.workDir.toFile().mkdirs()
            val roundJob = coroutineScope { launch { round() } }
            val busyJob = coroutineScope { launch { supervisor.waitForHighLoad() } }
            select {
              roundJob.onJoin { busyJob.cancel() }
              busyJob.onJoin {
                roundJob.cancel()
                supervisor.waitForLowLoad()
              }
            }
          } catch (e: CancellationException) {
            log.info("Agent round loop is terminated")
            throw e
          } catch (e: Exception) {
            log.warn("Round failed: ", e)
            delay(ctx.retryDelay.toMillis())
          } finally {
            ctx.workDir.toFile().deleteRecursively()
          }
        }
      }
    }
  }

  override suspend fun status() = AgentStatus(pid = 1, output = "", exitCode = null, alive = true)

  override suspend fun stop(): AgentStatus {
    job.cancelAndJoin()
    return AgentStatus(pid = 1, output = "", exitCode = 0, alive = false)
  }

  override fun close() {
    runBlocking { stop() }
  }

  private suspend fun round() {
    val assignment = assigner.assign(AgentTaskRequest(ctx.population, ctx.version))
    assignment.tasks
      .filter { filterByPolicy(it) }
      .map { task ->
        coroutineScope {
          launch {
            val executed = executeTask(task)
            val reviewed = proposeResult(executed)
            val submitted = uploadResult(reviewed)
            submitted?.let { updateHistory(submitted) }
          }
        }
      }.joinAll()

    delay(assignment.delay.toMillis())
  }

  private suspend fun filterByPolicy(task: AgentTask): Boolean {
    if (task.policy.dataAvailability != null) {
      val policy = task.policy.dataAvailability!!
      val actualCount = datasets.openRead(policy.datasetUri).count()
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
      val lastIterationNumber = history.findIteration(task.taskId)
      if (lastIterationNumber != null && lastIterationNumber + policy.iterationDelta >= task.iterationNumber) {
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
