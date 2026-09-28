package org.jetbrains.ifed.agent.core

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.slf4j.MDCContext
import org.jetbrains.ifed.engine.api.common.*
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
import org.jetbrains.ifed.dataset.common.ALLOWED_TYPE_PATTERN
import org.jetbrains.ifed.dataset.api.DynamicDatasetWriter
import org.jetbrains.ifed.dataset.common.DeclaredDatasetWriterImpl
import org.jetbrains.ifed.dataset.common.inheriting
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
  // off: a reissue abandons a registration the assigner holds for the rest of the long poll
  val datasetChangeReissue: Boolean = false,
  // shortest gap between two reissued task requests, so a burst of new datasets is reported as one change
  val datasetChangeThrottle: Duration = Duration.ofSeconds(5),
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

// mirrors the assigner's own descriptor validation (AssignerService.hasControlChars)
private fun hasControlChars(s: String) =
  s.any { it.code < 0x20 || it.code == 0x7F || it.code in 0x80..0x9F || it.code == 0x2028 || it.code == 0x2029 }

class AgentRuntime(
  private val ctx: AgentRuntimeContext,
  private val assigner: AssignerAgentApi,
  private val executor: TaskExecutor,
  private val history: TaskHistory,
  private val datasets: DatasetStorage,
  private val supervisor: SystemLoadDetector,
  // Set when the assigner was unreachable at creation, so dependencies and engines are still unresolved.
  // The loop retries it before its first round; dataset writing never waits for it.
  private val bootstrap: (suspend () -> Capabilities)? = null,
) : AgentApi {
  companion object {
    private const val EMPTY_RESPONSE_GUARD_MS = 1000L

    // mirrors the assigner's 64/5000/256 descriptor limits: an over-limit request is rejected whole
    private const val MAX_REPORTED_DATASETS = 48
    private const val MAX_REPORTED_FIELDS = 5000
    private const val MAX_REPORTED_FIELD_TEXT = 1024

    // the assigner's HTTP body cap is 4 MB for the whole request; stay well inside it, since a
    // PayloadTooLarge is rejected before validateDescriptors can say which dataset was at fault
    private const val MAX_REPORTED_BYTES = 1024 * 1024

    // ceiling for the round-level retry wait; not operator-configurable
    private const val MAX_ROUND_RETRY_MS = 120_000L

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

  // signalled when the agent opens a dataset for writing; conflated, since a burst is one change to report
  private val datasetChanges = Channel<Unit>(Channel.CONFLATED)

  // ctx carries what create() could prove; a deferred bootstrap replaces it once the engines answer
  @Volatile
  private var capabilities: Capabilities = ctx.capabilities

  @Volatile
  private var lastScanAt = 0L

  // datasetDescriptors() runs once per request, so an undescribable dataset warns once, not per report
  @Volatile
  private var descriptorDropWarned = false

  @Volatile
  private var descriptorCountWarned = false

  override fun status(): AgentStatus {
    val engines = buildSet {
      val e = capabilities.engine
      if (e.kotlin == true) add(ExecutionEngineType.KOTLIN)
      if (e.pytorch == true) add(ExecutionEngineType.PYTORCH)
    }
    return AgentStatus(engines = engines)
  }

  override fun <T : Any> dataset(clazz: KClass<T>): TypedDatasetWriterImpl<T> =
    opening { TypedDatasetWriterImpl(clazz, datasets, ctx.datasetRetention) }

  override fun dataset(name: String, schema: Map<String, String>, retention: RetentionPolicy?): DynamicDatasetWriter =
    opening { DeclaredDatasetWriterImpl(name, schema, datasets, resolveRetention(retention)) }

  // openToWrite inside the writer's constructor is what makes the dataset visible to list(), so the signal
  // goes out after the writer opens: a list read before that would not see the dataset the signal announces
  private inline fun <W> opening(writer: () -> W): W = try { writer() } finally { datasetChanges.trySend(Unit) }

  private fun resolveRetention(override: RetentionPolicy?) =
    override?.inheriting(ctx.datasetRetention) ?: ctx.datasetRetention

  override fun start() {
    datasets.list().forEach { datasets.openToWrite(it).close() }
    bg.launch {
      awaitBootstrap()
      executor.start()
      var failures = 0
      while (currentCoroutineContext().isActive) {
        try {
          // the round is a child of this loop, not of bg: as a root job of bg's SupervisorJob its
          // failure would reach onJoin as a normal completion and the retry below would never run
          coroutineScope {
            val roundJob = launch { round() }
            val busyJob = launch { supervisor.waitForHighLoad() }
            select {
              roundJob.onJoin { busyJob.cancel() }
              busyJob.onJoin {
                log.info("System load is high, cancelling the current round")
                roundJob.cancel()
                supervisor.waitForLowLoad()
              }
            }
          }
          failures = 0
        } catch (e: CancellationException) {
          log.info("Agent round loop is terminated")
          throw e
        } catch (e: Exception) {
          failures++
          val retryIn = retryMillis(failures).milliseconds
          reportRoundFailure(e, failures, retryIn)
          delay(retryIn)
        }
      }
    }
  }

  // Waits for what create() could not finish: an assigner outage leaves the dependencies the engines
  // need unresolved. Rounds are pointless until it lands — every task would be filtered out by
  // capabilities nothing has proven — but the datasets the collectors write are local and unaffected.
  private suspend fun awaitBootstrap() {
    val bootstrap = bootstrap ?: return
    var failures = 0
    RemoteLogSharing.withBootstrapMdc(ctx.population) {
      while (true) {
        try {
          capabilities = bootstrap()
          log.info("Engine bootstrap completed after {} failed attempt(s): {}", failures, capabilities.engine)
          return@withBootstrapMdc
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          failures++
          val retryIn = retryMillis(failures).milliseconds
          // no stack: a retried outage repeats one failure per attempt, and its stack names ktor, not us
          log.warn(
            "Engine bootstrap failed [category={}, failures={}]: {}, retrying in {}",
            ErrorClassifier.classify(e), failures, e.message ?: e::class.simpleName, retryIn,
          )
          delay(retryIn)
        }
      }
    }
  }

  // an outage outlives a round, so the wait doubles per consecutive failure instead of staying at
  // retryDelay: an agent offline for an hour must not poll the assigner every second for an hour
  private fun retryMillis(failures: Int): Long {
    val base = ctx.retryDelay.toMillis().coerceAtLeast(0)
    val doublings = (failures - 1).coerceIn(0, 20)
    return minOf(base shl doublings, maxOf(base, MAX_ROUND_RETRY_MS))
  }

  // an outage repeats one failure per round, so it never carries a stack; only an unexpected category
  // is an error, and only its first occurrence — a host that went offline is not a crash to report
  private fun reportRoundFailure(e: Exception, failures: Int, retryIn: kotlin.time.Duration) {
    val category = ErrorClassifier.classify(e)
    when {
      failures > 1 -> log.warn(
        "Round still failing [category={}, failures={}]: {}, retrying in {}",
        category, failures, e.message ?: e::class.simpleName, retryIn,
      )
      // no stack for an outage: it names ktor and the dispatcher, not the round, and repeats every retry
      category == ErrorCategory.NETWORK || category == ErrorCategory.TIMEOUT ->
        log.warn("Round failed [category=$category]: ${e.message ?: e::class.simpleName}, retrying in $retryIn")
      else -> log.error("Round failed [category=$category], retrying in $retryIn", e)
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
    val assignment = pollForTasks() ?: return
    log.debug("Agent assigned with tasks: session=${assignment.agentId} count=${assignment.tasks.size}")
    if (assignment.tasks.isEmpty()) {
      delay(EMPTY_RESPONSE_GUARD_MS.milliseconds)
      return
    }
    coroutineScope {
      assignment.tasks
        .map { task -> resolveDatasets(task.policy.dataAvailability).let { task to it } }
        .filter { (task, versions) -> filterByPolicy(task, versions) }
        .forEach { (task, versions) ->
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
                recordFailure(task, assignment.agentId, ErrorPhase.FEDERATE, category, e)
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
                recordFailure(executed.task, assignment.agentId, ErrorPhase.PROPOSE, category, e)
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
                  recordFailure(reviewed.task, assignment.agentId, ErrorPhase.UPLOAD, category, e)
                  return@withTaskMdc
                } catch (e: Exception) {
                  val category = ErrorClassifier.classify(e)
                  log.warn("Failed to submit task ${reviewed.task.taskId} [category=$category]: ", e)
                  recordFailure(reviewed.task, assignment.agentId, ErrorPhase.SUBMIT, category, e)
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

  // null means the request was reissued rather than answered, so the caller polls again
  private suspend fun pollForTasks(): AgentAssignment? {
    val reported = datasetDescriptors()
    val request =
      AgentTaskRequest(ctx.population, ctx.version, runtimeVersion, capabilities, ctx.workerCount, reported)
    if (!ctx.datasetChangeReissue) return assigner.assign(request)
    return coroutineScope {
      val poll = async { assigner.assign(request) }
      val changed = async { awaitDatasetChange(reported) }
      select<AgentAssignment?> {
        poll.onAwait {
          changed.cancel()
          it
        }
        changed.onAwait {
          poll.cancel()
          log.info("Reported datasets changed, reissuing the task request")
          null
        }
      }
    }
  }

  // the list decides, not the signal: a writer over an already reported dataset changes nothing
  private suspend fun awaitDatasetChange(reported: List<DatasetDescriptor>) {
    while (true) {
      datasetChanges.receive()
      val quiet = ctx.datasetChangeThrottle.toMillis() - (System.currentTimeMillis() - lastScanAt)
      if (quiet > 0) delay(quiet.milliseconds)
      lastScanAt = System.currentTimeMillis()
      if (datasetDescriptors() != reported) return
    }
  }

  private fun datasetDescriptors(): List<DatasetDescriptor> {
    val reportable = datasets.list()
      .filterNot { it.id.name.startsWith("__") }
      .map { meta ->
        DatasetDescriptor(
          name = meta.id.name,
          version = meta.id.version,
          fields = meta.fields.mapValues { (_, v) -> shortTypeName(v) },
        )
      }
      .map { describable(it) }
    // sorted so the reported subset is the same across rounds, restarts and hosts
    val ordered = reportable.sortedWith(compareBy({ it.name }, { it.version }))
    return withinBudget(ordered)
  }

  // over budget a descriptor loses its schema, never its place: a partial field map would misdescribe it
  private fun withinBudget(ordered: List<DatasetDescriptor>): List<DatasetDescriptor> {
    val kept = mutableListOf<DatasetDescriptor>()
    var bytes = 0
    var shrunk = 0
    for (descriptor in ordered) {
      if (kept.size >= MAX_REPORTED_DATASETS) break
      var entry = descriptor
      var size = estimatedBytes(entry)
      if (bytes + size > MAX_REPORTED_BYTES && !entry.truncated) {
        entry = truncated(entry)
        size = estimatedBytes(entry)
        shrunk++
      }
      if (bytes + size > MAX_REPORTED_BYTES) break
      kept.add(entry)
      bytes += size
    }
    if ((kept.size < ordered.size || shrunk > 0) && !descriptorCountWarned) {
      descriptorCountWarned = true
      log.warn(
        "Agent owns {} reportable datasets, reporting {} ({} without a schema) within the {}-descriptor and {}-byte budget",
        ordered.size, kept.size, shrunk, MAX_REPORTED_DATASETS, MAX_REPORTED_BYTES,
      )
    }
    return kept
  }

  // approximates the JSON the descriptor serializes to: quotes, colons and commas around each entry
  private fun estimatedBytes(descriptor: DatasetDescriptor): Int {
    var size = descriptor.name.length + descriptor.version.length + 32
    for ((field, type) in descriptor.fields) size += field.length + type.length + 8
    return size
  }

  // a schema the assigner would reject costs the dataset its schema, not its place in the request
  private fun describable(descriptor: DatasetDescriptor): DatasetDescriptor {
    val unsafe = descriptor.fields.size > MAX_REPORTED_FIELDS || descriptor.fields.any { (field, type) ->
      field.length > MAX_REPORTED_FIELD_TEXT || type.length > MAX_REPORTED_FIELD_TEXT ||
        hasControlChars(field) || hasControlChars(type) || !ALLOWED_TYPE_PATTERN.matches(type)
    }
    if (!unsafe) return descriptor
    if (!descriptorDropWarned) {
      descriptorDropWarned = true
      log.warn(
        "Dataset '{}' version {} exceeds the assigner's descriptor limits (fields={}), reporting it without a schema",
        descriptor.name, descriptor.version, descriptor.fields.size,
      )
    }
    return truncated(descriptor)
  }

  private fun truncated(descriptor: DatasetDescriptor): DatasetDescriptor =
    descriptor.copy(fields = emptyMap(), truncated = true)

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

  private suspend fun filterByPolicy(task: AgentTask, resolvedVersions: Map<String, List<String>>): Boolean {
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

    val require = task.policy.require
    if (!CapabilityMatcher.matches(capabilities, require)) {
      log.debug(
        "Skipping task {} due to capability requirements: require={}, actual={}",
        task.taskId,
        require,
        capabilities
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
        iterationId = result.task.iterationId,
        type = TaskEventType.SUCCESS,
      )
    )
  }

  private suspend fun recordFailure(task: AgentTask, agentId: String, phase: ErrorPhase, category: ErrorCategory, failure: Throwable) {
    val diagnostic = failure.diagnosedFailure()
    history.append(
      TaskEvent(
        taskId = task.taskId,
        iterationNumber = task.iterationNumber,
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
      reason = diagnostic?.reason ?: FailureReason.UNKNOWN,
      stage = diagnostic?.stage ?: ExecutionStage.UNKNOWN,
      context = diagnostic?.context?.takeIf { it.valid() }?.canonical(),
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
    MDC.put(RemoteLogSink.MDC_AGENT_ID, agentId)
    MDC.put(RemoteLogSink.MDC_TASK_ID, task.taskId)
    MDC.put(RemoteLogSink.MDC_POPULATION, task.population.name)
    MDC.put(RemoteLogSink.MDC_ITERATION_ID, task.iterationId)
    try {
      return withContext(MDCContext()) { block() }
    } finally {
      MDC.remove(RemoteLogSink.MDC_AGENT_ID)
      MDC.remove(RemoteLogSink.MDC_TASK_ID)
      MDC.remove(RemoteLogSink.MDC_POPULATION)
      MDC.remove(RemoteLogSink.MDC_ITERATION_ID)
    }
  }
}
