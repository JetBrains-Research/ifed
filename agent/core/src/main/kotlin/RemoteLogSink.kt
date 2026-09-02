package org.jetbrains.ifed.agent.core

import kotlinx.coroutines.*
import org.jetbrains.ifed.assigner.api.http.AgentLogBatch
import org.jetbrains.ifed.assigner.api.http.AgentLogEntry
import org.jetbrains.ifed.assigner.api.http.AssignerAgentApi

/**
 * Framework-neutral transport for shared agent logs: buffers entries, groups them per task and ships
 * them to the assigner. It knows nothing about the logging framework in use — [LogbackRemoteAppender]
 * and [JulRemoteHandler] are the thin adapters that feed it.
 */
class RemoteLogSink(
  private val assigner: AssignerAgentApi,
) {
  companion object {
    const val MDC_AGENT_ID = "ifed.agentId"
    const val MDC_TASK_ID = "ifed.taskId"
    const val MDC_POPULATION = "ifed.population"
    const val MDC_ITERATION_ID = "ifed.iterationId"
    const val MDC_STAGE = "ifed.stage"
    const val STAGE_BOOTSTRAP = "bootstrap"

    private const val MAX_BUFFER_SIZE = 50
    private const val FLUSH_INTERVAL_MS = 2000L
    private const val CLOSE_TIMEOUT_MS = 3000L
  }

  private val lock = Any()
  private val buffer = mutableListOf<BufferedEntry>()
  private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
  private var flushJob: Job? = null

  private data class BatchKey(
    val agentId: String,
    val taskId: String,
    val population: String,
    val iterationId: String?,
  )

  private data class BufferedEntry(
    val key: BatchKey,
    val entry: AgentLogEntry,
  )

  fun start() {
    flushJob = scope.launch {
      while (isActive) {
        delay(FLUSH_INTERVAL_MS)
        val batches = drain()
        batches?.forEach { sendBatch(it) }
      }
    }
  }

  /**
   * Buffers one log entry. An entry is attributed either by the task ids in [mdc] or by a stage marker
   * ([MDC_STAGE], for the startup window that runs before any task exists); anything else is dropped,
   * because the assigner has nowhere to file it.
   */
  fun submit(
    millis: Long,
    level: String,
    logger: String?,
    message: String,
    thrown: Throwable? = null,
    mdc: Map<String, String>,
  ) {
    val stage = mdc[MDC_STAGE]
    val agentId = mdc[MDC_AGENT_ID]
    val taskId = mdc[MDC_TASK_ID]
    if (stage == null && (agentId == null || taskId == null)) return

    val buffered = BufferedEntry(
      key = BatchKey(
        // the server hands out an agent id per assignment, so startup has none to report
        agentId = agentId ?: "",
        taskId = taskId ?: stage ?: "",
        population = mdc[MDC_POPULATION] ?: "",
        iterationId = mdc[MDC_ITERATION_ID],
      ),
      entry = AgentLogEntry(
        level = level,
        message = if (thrown == null) message else "$message | ${thrown.javaClass.name}: ${thrown.message}",
        loggerName = logger,
        timestamp = millis,
      ),
    )

    val batches = synchronized(lock) {
      buffer.add(buffered)
      if (buffer.size >= MAX_BUFFER_SIZE) drainLocked() else null
    }
    batches?.let { scope.launch { it.forEach { b -> sendBatch(b) } } }
  }

  fun stop() {
    flushJob?.cancel()
    val batches = drain()
    if (batches != null) {
      runBlocking {
        withTimeoutOrNull(CLOSE_TIMEOUT_MS) {
          batches.forEach { sendBatch(it) }
        }
      }
    }
    scope.cancel()
  }

  private fun drain(): List<AgentLogBatch>? = synchronized(lock) { drainLocked() }

  private fun drainLocked(): List<AgentLogBatch>? {
    if (buffer.isEmpty()) return null

    val batches = buffer
      .groupBy { it.key }
      .map { (key, entries) ->
        AgentLogBatch(
          agentId = key.agentId,
          taskId = key.taskId,
          population = key.population,
          iterationId = key.iterationId,
          entries = entries.map { it.entry },
        )
      }
    buffer.clear()
    return batches
  }

  private suspend fun sendBatch(batch: AgentLogBatch) {
    try {
      assigner.ingestLogs(batch)
    } catch (_: Exception) {
      // fire-and-forget: log forwarding must never affect agent operation
    }
  }
}
