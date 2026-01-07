package org.jetbrains.ifed.agent.core

import kotlinx.coroutines.*
import kotlinx.coroutines.selects.select
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.assigner.api.http.*
import org.jetbrains.ifed.dataset.api.DatasetStorage
import org.jetbrains.ifed.population.Version
import org.slf4j.Logger
import org.slf4j.LoggerFactory.getLogger
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import kotlin.coroutines.cancellation.CancellationException
import kotlin.io.path.deleteIfExists

data class AgentRuntimeV2Context(
  val population: String,
  val version: Version,
  val retryDelay: Duration,
)

private data class TaskExecutionResult(
  val task: AgentTask,
  val path: Path,
)

private data class TaskReviewedResult(
  val task: AgentTask,
  val upload: AgentProposalUpload?,
  val path: Path,
)

private data class TaskSubmittedResult(
  val task: AgentTask,
)

data class AgentStatus(
  val pid: Long,
  val output: String,
  val exitCode: Int?,
  val alive: Boolean = exitCode == null
)

class AgentRuntime(
  private val ctx: AgentRuntimeV2Context,
  private val assigner: AssignerApi,
  private val executor: TaskExecutor,
  private val history: TaskHistory,
  private val datasets: DatasetStorage,
  private val supervisor: SystemLoadDetector,
) : AutoCloseable {
  companion object {
    val log: Logger = getLogger(AgentRuntime::class.java)
  }

  private val background = CoroutineScope(Dispatchers.Default + SupervisorJob())
  private var job: Job? = null

  fun start() {
    job = background.launch {
      while (currentCoroutineContext().isActive) {
        try {
          val roundJob = background.launch { round() }
          val busyJob = background.launch { supervisor.waitForHighLoad() }
          select {
            roundJob.onJoin { busyJob.cancel() }
            busyJob.onJoin {
              log.info("System load is high, cancelling the current round")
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
        }
      }
    }
  }

  fun status() = AgentStatus(pid = 1, output = "", exitCode = null, alive = true)

  suspend fun stop(): AgentStatus {
    job?.cancelAndJoin()
    return AgentStatus(pid = 1, output = "", exitCode = 0, alive = false)
  }

  override fun close() {
    runBlocking { stop() }
    history.close()
  }

  private suspend fun round() {
    val assignment = assigner.assign(AgentTaskRequest(ctx.population, ctx.version))
    assignment.tasks
      .filter { filterByPolicy(it) }
      .map { task ->
        coroutineScope {
          launch {
            val executed = executeTask(task, assignment.agentId)
            try {
              val reviewed = proposeResult(executed, assignment.agentId)
              val submitted = submitResult(reviewed, assignment.agentId)
              submitted?.let { updateHistory(submitted) }
            } catch (e: Exception) {
              // todo: collect and report exceptions to the server, on server-side decide: ignore or fail the whole task
              log.warn("Failed to upload result for task ${executed.task.taskId}: ", e)
            } finally {
              executed.path.deleteIfExists()
            }
          }
        }
      }.joinAll()

    delay(assignment.delay.toMillis())
  }

  private suspend fun filterByPolicy(task: AgentTask): Boolean {
    if (task.policy.dataAvailability != null) {
      val policy = task.policy.dataAvailability!!
      val actualCount = datasets.openToRead(policy.dataset).use { it.count() }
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

  private suspend fun executeTask(task: AgentTask, agentId: String): TaskExecutionResult {
    log.info("Agent executes task: task=${task.taskId}, agent=$agentId")
    val resultPath = executor.execute(task)
    return TaskExecutionResult(task, resultPath)
  }

  private suspend fun proposeResult(proposedResult: TaskExecutionResult, agentId: String): TaskReviewedResult {
    log.info("Agent proposes result: task=${proposedResult.task.taskId}, agent=$agentId")
    val resultSize = withContext(Dispatchers.IO) { Files.size(proposedResult.path) }
    val decision = assigner.propose(
      AgentProposal(
        agentId = proposedResult.task.agentIdDeprecated,
        iterationId = proposedResult.task.iterationId,
        sizeMb = resultSize / 1024 / 1024
      )
    )

    return TaskReviewedResult(proposedResult.task, decision.upload, proposedResult.path)
  }

  private suspend fun submitResult(reviewedResult: TaskReviewedResult, agentId: String): TaskSubmittedResult? {
    if (reviewedResult.upload == null) {
      log.info("Agent result declined: task=${reviewedResult.task.taskId}, agent=$agentId")
      return null
    }

    log.info("Agent result accepted: task=${reviewedResult.task.taskId}, agent=$agentId")
    val storage = createArtifactStorage(reviewedResult.upload.storage)
    val uploaded = storage.upload(reviewedResult.path, reviewedResult.upload.checkpoint)
    log.info("Agent result uploaded: task=${reviewedResult.task.taskId}, agent=$agentId")
    val submissionOk = assigner.submit(
      AgentSubmission(
        agentId = reviewedResult.task.agentIdDeprecated,
        iterationId = reviewedResult.task.iterationId,
        checksum = uploaded.checksum,
      )
    )

    log.info("Agent result submitted: task=${reviewedResult.task.taskId}, agent=$agentId, ok=$submissionOk")
    return if (submissionOk) TaskSubmittedResult(reviewedResult.task) else null
  }

  private suspend fun updateHistory(result: TaskSubmittedResult) {
    history.append(TaskEvent(result.task.taskId, result.task.iterationNumber))
  }
}
