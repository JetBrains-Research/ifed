package org.jetbrains.ifed.agent.core

import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.AppenderBase
import kotlinx.coroutines.*
import org.jetbrains.ifed.assigner.api.http.AgentLogBatch
import org.jetbrains.ifed.assigner.api.http.AgentLogEntry
import org.jetbrains.ifed.assigner.api.http.AssignerAgentApi

class RemoteLogAppender(
  private val assigner: AssignerAgentApi,
) : AppenderBase<ILoggingEvent>() {
  companion object {
    const val MDC_AGENT_ID = "ifed.agentId"
    const val MDC_TASK_ID = "ifed.taskId"
    const val MDC_POPULATION = "ifed.population"
    const val MDC_ITERATION_ID = "ifed.iterationId"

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

  override fun start() {
    super.start()
    flushJob = scope.launch {
      while (isActive) {
        delay(FLUSH_INTERVAL_MS)
        val batches = drain()
        batches?.forEach { sendBatch(it) }
      }
    }
  }

  override fun append(event: ILoggingEvent) {
    val agentId = event.mdcPropertyMap[MDC_AGENT_ID] ?: return
    val taskId = event.mdcPropertyMap[MDC_TASK_ID] ?: return

    val buffered = BufferedEntry(
      key = BatchKey(
        agentId = agentId,
        taskId = taskId,
        population = event.mdcPropertyMap[MDC_POPULATION] ?: "",
        iterationId = event.mdcPropertyMap[MDC_ITERATION_ID],
      ),
      entry = AgentLogEntry(
        level = event.level.toString(),
        message = event.formattedMessage,
        loggerName = event.loggerName,
        timestamp = event.timeStamp,
      ),
    )

    val batches = synchronized(lock) {
      buffer.add(buffered)
      if (buffer.size >= MAX_BUFFER_SIZE) drainLocked() else null
    }
    batches?.let { scope.launch { it.forEach { b -> sendBatch(b) } } }
  }

  override fun stop() {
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
    super.stop()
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
