package org.jetbrains.ifed.agent.core

import kotlinx.coroutines.*
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.slf4j.MDCContext
import org.jetbrains.ifed.agent.api.AgentApi
import org.jetbrains.ifed.agent.api.AgentStatus
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorage
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.api.withOverride
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.assigner.api.http.*
import org.jetbrains.ifed.common.std.resourceOrNull
import org.jetbrains.ifed.common.types.Capabilities
import org.jetbrains.ifed.common.types.CapabilityMatcher
import org.jetbrains.ifed.common.types.DataAvailabilityPolicy
import org.jetbrains.ifed.dataset.api.DatasetIdentity
import org.jetbrains.ifed.dataset.api.DatasetStorage
import org.jetbrains.ifed.dataset.api.RetentionPolicy
import org.jetbrains.ifed.dataset.common.TypedDatasetWriterImpl
import org.jetbrains.ifed.dataset.common.shortTypeName
import org.jetbrains.ifed.population.Version
import org.slf4j.Logger
import org.slf4j.LoggerFactory.getLogger
import org.slf4j.MDC
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException
import kotlin.io.path.deleteIfExists
import kotlin.reflect.KClass
import kotlin.time.Duration.Companion.milliseconds

data class AgentRuntimeContext(
  val population: String,
  val version: Version,
  val retryDelay: Duration,
  val datasetRetention: RetentionPolicy,
  val storageOverride: ArtifactStorageSpec? = null,
  val capabilities: Capabilities,
  val workerCount: Int = 1,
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
  private val assigner: AssignerAgentApi,
  private val executor: TaskExecutor,
  private val history: TaskHistory,
  private val datasets: DatasetStorage,
  private val supervisor: SystemLoadDetector,
) : AgentApi {
  companion object {
    private const val EMPTY_RESPONSE_GUARD_MS = 1000L
    private val log: Logger = getLogger(AgentRuntime::class.java)

    // Agent build version baked into the jar at build time (agent/VERSION); not operator-configurable.
    private val runtimeVersion: Version =
      resourceOrNull(AgentRuntime::class.java.classLoader, "agent-version.txt")
        ?.let { Version.parse(it) } ?: Version(0, 0, 0)
  }

  private val exceptionHandler = CoroutineExceptionHandler { _, e ->
    log.error("Unhandled exception in agent coroutine", e)
  }
  private val bg = CoroutineScope(Dispatchers.Default + SupervisorJob() + exceptionHandler)
  private val submitStorageCache = ConcurrentHashMap<ArtifactStorageSpec, ArtifactStorage>()

  // Cached descriptor projection — invalidated whenever the agent opens a dataset for writing.
  @Volatile
  private var datasetCache: List<DatasetDescriptor>? = null

  override fun status(): AgentStatus {
    val engines = buildSet {
      val e = ctx.capabilities.engine
      if (e.kotlin == true) add(ExecutionEngineType.KOTLIN)
      if (e.pytorch == true) add(ExecutionEngineType.PYTORCH)
    }
    return AgentStatus(engines = engines)
  }

  override fun <T : Any> dataset(clazz: KClass<T>): TypedDatasetWriterImpl<T> {
    datasetCache = null
    return TypedDatasetWriterImpl(clazz, datasets, ctx.datasetRetention)
  }

  override fun start() {
    datasets.list().forEach { datasets.openToWrite(it).close() }
    datasetCache = null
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
          delay(ctx.retryDelay.toMillis().milliseconds)
        }
      }
    }
  }

  override suspend fun stop() {
    bg.coroutineContext.job.cancelAndJoin()
  }

  override fun close() {
    runBlocking { stop() }
    submitStorageCache.values.forEach { it.close() }
    submitStorageCache.clear()
    history.close()
    executor.close()
    datasets.close()
  }

  private suspend fun round() {
    log.debug("Agent requests tasks")
    val assignment = assigner.assign(
      AgentTaskRequest(ctx.population, ctx.version, runtimeVersion, ctx.capabilities, ctx.workerCount, datasetDescriptors())
    )
    log.debug("Agent assigned with tasks: session=${assignment.agentId} count=${assignment.tasks.size}")
    if (assignment.tasks.isEmpty()) {
      delay(EMPTY_RESPONSE_GUARD_MS.milliseconds)
      return
    }
    coroutineScope {
      // Reserved within this round: history.append happens later, so the batch must not self-approve twice.
      val acceptedIndexByGroup = mutableMapOf<String, Long>()
      for (task in assignment.tasks) {
        val versions = resolveDatasets(task.policy.dataAvailability)
        if (!filterByPolicy(task, versions, acceptedIndexByGroup)) continue
        acceptedIndexByGroup.merge(task.separationGroup(), task.separationIndex(), ::maxOf)
        log.info("Executing task ${task.taskId} for agent ${assignment.agentId}")
        val datasetSlice = task.policy.dataAvailability
          .mapNotNull { policy -> policy.slice?.let { policy.dataset to it } }
          .toMap()
        launch {
          withTaskMdc(assignment.agentId, task) {
            val executed = try {
              executeTask(task, assignment.agentId, versions, datasetSlice)
            } catch (e: CancellationException) {
              throw e
            } catch (e: Exception) {
              val category = ErrorClassifier.classify(e)
              log.warn("Failed to execute task ${task.taskId} [category=$category]: ", e)
              recordFailure(task, assignment.agentId, ErrorPhase.FEDERATE, category)
              return@withTaskMdc
            }

            val reviewed = try {
              proposeResult(executed, assignment.agentId)
            } catch (e: CancellationException) {
              executed.path.deleteIfExists()
              throw e
            } catch (e: Exception) {
              val category = ErrorClassifier.classify(e)
              log.warn("Failed to propose task ${executed.task.taskId} [category=$category]: ", e)
              recordFailure(executed.task, assignment.agentId, ErrorPhase.PROPOSE, category)
              executed.path.deleteIfExists()
              return@withTaskMdc
            }

            try {
              val submitted = try {
                submitResult(reviewed, assignment.agentId)
              } catch (e: CancellationException) {
                throw e
              } catch (e: UploadFailedException) {
                val category = ErrorClassifier.classify(e.cause ?: e)
                log.warn("Failed to upload task ${reviewed.task.taskId} [category=$category]: ", e)
                recordFailure(reviewed.task, assignment.agentId, ErrorPhase.UPLOAD, category)
                return@withTaskMdc
              } catch (e: Exception) {
                val category = ErrorClassifier.classify(e)
                log.warn("Failed to submit task ${reviewed.task.taskId} [category=$category]: ", e)
                recordFailure(reviewed.task, assignment.agentId, ErrorPhase.SUBMIT, category)
                return@withTaskMdc
              }
              submitted?.let { updateHistory(submitted) }
            } finally {
              executed.path.deleteIfExists()
              executed.path.parent?.toFile()?.delete()
            }
          }
        }
      }
    }

    log.debug("Round completed, re-entering long-poll")
  }

  private fun datasetDescriptors(): List<DatasetDescriptor> {
    datasetCache?.let { return it }
    val projected = datasets.list()
      .filterNot { it.id.name.startsWith("__") }
      .map { meta ->
        DatasetDescriptor(
          name = meta.id.name,
          version = meta.id.version,
          fields = meta.fields.mapValues { (_, v) -> shortTypeName(v) },
        )
      }
    datasetCache = projected
    return projected
  }

  private fun resolveDatasets(policies: List<DataAvailabilityPolicy>): Map<String, List<String>> {
    return policies.associate { policy ->
      val requiredVersion = policy.version
      val requiredFields = policy.fields.keys
      val versions =
        if (requiredVersion != null) listOf(requiredVersion)
        else if (requiredFields.isEmpty()) emptyList()
        else {
          datasets.list()
            .filter { it.id.name == policy.dataset && it.fields.keys.containsAll(requiredFields) }
            .map { it.id.version }
        }

      if (versions.isEmpty()) {
        log.debug("No compatible versions for dataset '{}' with fields {}", policy.dataset, policy.fields)
      }

      policy.dataset to versions
    }
  }

  private suspend fun filterByPolicy(
    task: AgentTask,
    resolvedVersions: Map<String, List<String>>,
    acceptedIndexByGroup: Map<String, Long>,
  ): Boolean {
    if (history.hasFailure(task.iterationId)) {
      log.debug(
        "Skipping task ${task.taskId} (iteration ${task.iterationId}) due to previous failure"
      )
      return false
    }

    for (policy in task.policy.dataAvailability) {
      val versions = resolvedVersions[policy.dataset] ?: return false
      if (versions.isEmpty()) return false
      val totalCount = versions.sumOf { v ->
        datasets.openToRead(DatasetIdentity(policy.dataset, v)).use { it.count() }
      }
      if (totalCount < policy.minCount) {
        log.debug(
          "Skipping task ${task.taskId} due to dataAvailability policy: " +
            "dataset=${policy.dataset}, minCount=${policy.minCount}, actualCount=$totalCount"
        )

        return false
      }
    }

    val sep = task.policy.assignSeparation
    val group = task.separationGroup()
    val current = task.separationIndex()
    // Highest index already committed for this group: persisted history, plus anything reserved this round.
    val persisted = history.lastIndexForGroup(group)
    val reserved = acceptedIndexByGroup[group]
    val last = if (persisted == null || reserved == null) persisted ?: reserved else maxOf(persisted, reserved)
    if (last != null && last + sep.iterationDelta >= current) {
      log.debug(
        "Skipping task {} due to assignSeparation policy: group={}, iterationDelta={}, last={}, current={}",
        task.taskId, group, sep.iterationDelta, last, current
      )

      return false
    }

    val require = task.policy.require
    if (!CapabilityMatcher.matches(ctx.capabilities, require)) {
      log.debug(
        "Skipping task {} due to capability requirements: require={}, actual={}",
        task.taskId,
        require,
        ctx.capabilities
      )
      return false
    }

    return true
  }

  private suspend fun executeTask(
    task: AgentTask,
    sessionId: String,
    datasets: Map<String, List<String>>,
    datasetSlice: Map<String, Int>,
  ): TaskExecutionResult {
    log.info("Agent executes task: task=${task.taskId}, session=$sessionId")
    log.debug(
      "Task details: engine={}, iteration={}, population={}",
      task.engine.type,
      task.iterationNumber,
      task.population.name
    )
    log.debug("Datasets: {}", datasets.map { (name, versions) -> "$name[${versions.size} versions]" })
    val resultPath = executor.execute(task, datasets, datasetSlice)
    val resultSize = withContext(Dispatchers.IO) { Files.size(resultPath) }
    log.debug("Execution complete, result: {} ({} bytes)", resultPath.fileName, resultSize)
    return TaskExecutionResult(task, sessionId, resultPath)
  }

  private suspend fun proposeResult(proposedResult: TaskExecutionResult, sessionId: String): TaskReviewedResult {
    log.info("Agent proposes result: task=${proposedResult.task.taskId}, session=$sessionId")
    val resultSize = withContext(Dispatchers.IO) { Files.size(proposedResult.path) }
    log.debug("Proposal: sizeMb=${resultSize / 1024 / 1024}, iteration=${proposedResult.task.iterationId}")
    val decision = assigner.propose(
      AgentProposal(
        agentId = proposedResult.agentId,
        iterationId = proposedResult.task.iterationId,
        sizeMb = resultSize / 1024 / 1024
      )
    )
    log.debug("Proposal decision: upload=${decision.upload != null}")

    return TaskReviewedResult(proposedResult.task, proposedResult.agentId, decision.upload, proposedResult.path)
  }

  private suspend fun submitResult(reviewedResult: TaskReviewedResult, sessionId: String): TaskSubmittedResult? {
    if (reviewedResult.upload == null) {
      log.info("Agent result declined: task=${reviewedResult.task.taskId}, session=$sessionId")
      return null
    }

    log.info("Agent result accepted: task=${reviewedResult.task.taskId}, session=$sessionId")
    val storageSpec = reviewedResult.upload.storage.withOverride(ctx.storageOverride)
    val storage = submitStorageCache.computeIfAbsent(storageSpec) { createArtifactStorage(it) }
    log.debug("Uploading to: ${reviewedResult.upload.path}")
    val uploaded = try {
      storage.upload(reviewedResult.path, reviewedResult.upload.path)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      throw UploadFailedException(e)
    }
    log.info("Agent result uploaded: task=${reviewedResult.task.taskId}, session=$sessionId")
    log.debug("Upload checksum: ${uploaded.checksum}")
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

  private class UploadFailedException(cause: Throwable) : RuntimeException(cause.message, cause)

  private suspend fun updateHistory(result: TaskSubmittedResult) {
    history.append(
      TaskEvent(
        taskId = result.task.taskId,
        iterationNumber = result.task.iterationNumber,
        separationGroupKey = result.task.separationGroup(),
        separationIndex = result.task.separationIndex(),
        iterationId = result.task.iterationId,
        type = TaskEventType.SUCCESS,
      )
    )
  }

  private suspend fun recordFailure(task: AgentTask, agentId: String, phase: ErrorPhase, category: ErrorCategory) {
    history.append(
      TaskEvent(
        taskId = task.taskId,
        iterationNumber = task.iterationNumber,
        separationGroupKey = task.separationGroup(),
        separationIndex = task.separationIndex(),
        iterationId = task.iterationId,
        type = TaskEventType.FAILURE,
      )
    )
    val report = AgentAbort(
      agentId = agentId,
      taskId = task.taskId,
      iterationId = task.iterationId,
      iterationNumber = task.iterationNumber,
      population = task.population.name,
      phase = phase,
      category = category,
      timestamp = System.currentTimeMillis(),
    )
    try {
      assigner.abort(AgentAbortBatch(listOf(report)))
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      log.debug("Failed to report error: {}", e.message)
    }
  }

  private suspend fun <T> withTaskMdc(agentId: String, task: AgentTask, block: suspend () -> T): T {
    MDC.put(RemoteLogAppender.MDC_AGENT_ID, agentId)
    MDC.put(RemoteLogAppender.MDC_TASK_ID, task.taskId)
    MDC.put(RemoteLogAppender.MDC_POPULATION, task.population.name)
    MDC.put(RemoteLogAppender.MDC_ITERATION_ID, task.iterationId)
    try {
      return withContext(MDCContext()) { block() }
    } finally {
      MDC.remove(RemoteLogAppender.MDC_AGENT_ID)
      MDC.remove(RemoteLogAppender.MDC_TASK_ID)
      MDC.remove(RemoteLogAppender.MDC_POPULATION)
      MDC.remove(RemoteLogAppender.MDC_ITERATION_ID)
    }
  }
}

// single source of group/index resolution for the filter and history-record sites
private fun AgentTask.separationGroup(): String =
  policy.assignSeparation.separationGroupKey?.takeUnless(String::isBlank) ?: taskId

private fun AgentTask.separationIndex(): Long =
  iterationNumber + policy.assignSeparation.separationBaseIndex
