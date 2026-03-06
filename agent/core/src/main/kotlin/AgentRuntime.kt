package org.jetbrains.ifed.agent.core

import kotlinx.coroutines.*
import kotlinx.coroutines.selects.select
import org.jetbrains.ifed.agent.api.AgentApi
import org.jetbrains.ifed.agent.api.Dataset
import org.jetbrains.ifed.agent.api.TypedDatasetWriter
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.api.withOverride
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.assigner.api.http.*
import org.jetbrains.ifed.dataset.api.*
import org.jetbrains.ifed.population.Version
import org.slf4j.Logger
import org.slf4j.LoggerFactory.getLogger
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import kotlin.coroutines.cancellation.CancellationException
import kotlin.io.path.deleteIfExists
import kotlin.reflect.KClass
import kotlin.reflect.full.findAnnotation
import kotlin.reflect.full.memberProperties
import kotlin.reflect.jvm.isAccessible

data class AgentRuntimeContext(
  val population: String,
  val version: Version,
  val retryDelay: Duration,
  val storageOverride: ArtifactStorageSpec? = null,
  val datasetRetention: RetentionPolicy = RetentionPolicy(),
)

private data class TaskExecutionResult(
  val task: AgentTask,
  val agentId: String,
  val path: Path,
)

private data class TaskReviewedResult(
  val task: AgentTask,
  val agentId: String,
  val upload: AgentProposalUpload?,
  val path: Path,
)

private data class TaskSubmittedResult(
  val task: AgentTask,
)

class AgentRuntime(
  private val ctx: AgentRuntimeContext,
  private val assigner: AssignerApi,
  private val executor: TaskExecutor,
  private val history: TaskHistory,
  private val datasets: DatasetStorage,
  private val supervisor: SystemLoadDetector,
) : AgentApi {
  companion object {
    val log: Logger = getLogger(AgentRuntime::class.java)
  }

  private val bg = CoroutineScope(Dispatchers.Default + SupervisorJob())

  override fun <T : Any> dataset(clazz: KClass<T>): TypedDatasetWriter<T> {
    val annotation = clazz.findAnnotation<Dataset>()
      ?: error("Class ${clazz.qualifiedName} must be annotated with @Dataset")

    val metadata = DatasetMetadata(
      name = annotation.name,
      recordClass = clazz.qualifiedName,
      fields = extractFields(clazz),
    )

    val retention = resolveRetention(annotation)
    val writer = datasets.openToWrite(metadata, retention)
    val version = metadata.version()
    val extractors = buildFieldExtractors(clazz)
    return TypedDatasetWriterImpl(writer, version, extractors)
  }

  private fun resolveRetention(ann: Dataset) = RetentionPolicy(
    maxSizeBytes = if (ann.maxSizeBytes >= 0) ann.maxSizeBytes else ctx.datasetRetention.maxSizeBytes,
    maxAge = if (ann.maxAgeHours >= 0) Duration.ofHours(ann.maxAgeHours) else ctx.datasetRetention.maxAge
  )

  private fun <T : Any> buildFieldExtractors(clazz: KClass<T>): List<Pair<String, (T) -> Any?>> {
    // Try Kotlin reflection first
    val props = try {
      clazz.memberProperties.toList()
    } catch (_: Exception) {
      null
    }

    if (!props.isNullOrEmpty()) {
      return props.map { prop ->
        @Suppress("UNCHECKED_CAST")
        val p = prop
        p.isAccessible = true
        p.name to { record: T -> p.get(record) }
      }
    }

    // Fallback to Java reflection (for ByteBuddy-generated classes)
    return clazz.java.declaredFields
      .filter { !java.lang.reflect.Modifier.isStatic(it.modifiers) }
      .map { field ->
        field.isAccessible = true
        field.name to { record: T -> field.get(record) }
      }
  }

  override fun start() {
    datasets.openAllForWrite(ctx.datasetRetention)
    bg.launch {
      executor.start()
      while (currentCoroutineContext().isActive) {
        try {
          val roundJob = bg.launch { round() }
          val busyJob = bg.launch { supervisor.waitForHighLoad() }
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

  override suspend fun stop() {
    bg.cancel()
  }

  override fun close() {
    runBlocking { stop() }
    history.close()
    executor.close()
    datasets.close()
  }

  private suspend fun round() {
    log.debug("Agent requests tasks")
    val assignment = assigner.assign(AgentTaskRequest(ctx.population, ctx.version))
    log.debug("Agent assigned with tasks: session=${assignment.agentId} count=${assignment.tasks.size}")
    assignment.tasks
      .filter { filterByPolicy(it) }
      .map { task ->
        log.info("Executing task ${task.taskId} for agent ${assignment.agentId}")
        coroutineScope {
          launch {
            val executed = try {
              executeTask(task, assignment.agentId)
            } catch (e: CancellationException) {
              throw e
            } catch (e: Exception) {
              log.warn("Failed to execute task ${task.taskId}: ", e)
              recordFailure(task)
              return@launch
            }

            try {
              val reviewed = proposeResult(executed, assignment.agentId)
              val submitted = submitResult(reviewed, assignment.agentId)
              submitted?.let { updateHistory(submitted) }
            } catch (e: CancellationException) {
              throw e
            } catch (e: Exception) {
              log.warn("Failed to submit task ${executed.task.taskId}: ", e)
              recordFailure(executed.task)
            } finally {
              executed.path.deleteIfExists()
            }
          }
        }
      }.joinAll()

    log.debug("Waiting for next task assignment in ${assignment.delay.toMillis()}ms")
    delay(assignment.delay.toMillis())
  }

  private suspend fun filterByPolicy(task: AgentTask): Boolean {
    if (history.hasFailure(task.iterationId)) {
      log.debug(
        "Skipping task ${task.taskId} (iteration ${task.iterationId}) due to previous failure"
      )
      return false
    }

    for (policy in task.policy.dataAvailability) {
      val actualCount = datasets.openToRead(policy.dataset, policy.version).use { it.count() }
      if (actualCount < policy.minCount) {
        log.debug(
          "Skipping task ${task.taskId} due to dataAvailability policy: " +
            "dataset=${policy.dataset}, minCount=${policy.minCount}, actualCount=$actualCount"
        )

        return false
      }
    }

    val policy = task.policy.assignSeparation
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

    return true
  }

  private suspend fun executeTask(task: AgentTask, sessionId: String): TaskExecutionResult {
    log.info("Agent executes task: task=${task.taskId}, session=$sessionId")
    val datasetVersions = task.policy.dataAvailability.associate { it.dataset to it.version }
    val resultPath = executor.execute(task, datasetVersions)
    return TaskExecutionResult(task, sessionId, resultPath)
  }

  private suspend fun proposeResult(proposedResult: TaskExecutionResult, sessionId: String): TaskReviewedResult {
    log.info("Agent proposes result: task=${proposedResult.task.taskId}, session=$sessionId")
    val resultSize = withContext(Dispatchers.IO) { Files.size(proposedResult.path) }
    val decision = assigner.propose(
      AgentProposal(
        agentId = proposedResult.agentId,
        iterationId = proposedResult.task.iterationId,
        sizeMb = resultSize / 1024 / 1024
      )
    )

    return TaskReviewedResult(proposedResult.task, proposedResult.agentId, decision.upload, proposedResult.path)
  }

  private suspend fun submitResult(reviewedResult: TaskReviewedResult, sessionId: String): TaskSubmittedResult? {
    if (reviewedResult.upload == null) {
      log.info("Agent result declined: task=${reviewedResult.task.taskId}, session=$sessionId")
      return null
    }

    log.info("Agent result accepted: task=${reviewedResult.task.taskId}, session=$sessionId")
    val uploaded = createArtifactStorage(reviewedResult.upload.storage.withOverride(ctx.storageOverride)).use {
      it.upload(reviewedResult.path, reviewedResult.upload.path)
    }
    log.info("Agent result uploaded: task=${reviewedResult.task.taskId}, session=$sessionId")
    val submissionOk = assigner.submit(
      AgentSubmission(
        agentId = reviewedResult.agentId,
        iterationId = reviewedResult.task.iterationId,
        checksum = uploaded.checksum,
      )
    )

    log.info("Agent result submitted: task=${reviewedResult.task.taskId}, session=$sessionId, ok=$submissionOk")
    return if (submissionOk) TaskSubmittedResult(reviewedResult.task) else null
  }

  private suspend fun updateHistory(result: TaskSubmittedResult) {
    history.append(
      TaskEvent(
        taskId = result.task.taskId,
        iterationNumber = result.task.iterationNumber,
        iterationId = result.task.iterationId,
        type = TaskEventType.SUCCESS,
      )
    )
  }

  private suspend fun recordFailure(task: AgentTask) {
    history.append(
      TaskEvent(
        taskId = task.taskId,
        iterationNumber = task.iterationNumber,
        iterationId = task.iterationId,
        type = TaskEventType.FAILURE,
      )
    )
  }
}
