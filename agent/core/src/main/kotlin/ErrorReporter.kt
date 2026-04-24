package org.jetbrains.ifed.agent.core

import kotlinx.coroutines.*
import org.jetbrains.ifed.assigner.api.http.AgentErrorReport
import org.jetbrains.ifed.assigner.api.http.AgentErrorReportBatch
import org.jetbrains.ifed.assigner.api.http.AssignerApi
import org.slf4j.Logger
import org.slf4j.LoggerFactory

/**
 * Buffers classified [AgentErrorReport] instances and periodically flushes them to the
 * assigner via [AssignerApi.reportErrors]. Exceptions thrown by the assigner call are
 * swallowed — error reporting is fire-and-forget and must never destabilize the agent.
 */
interface ErrorReporter : AutoCloseable {
  fun enqueue(report: AgentErrorReport)
  override fun close()

  companion object {
    fun create(assigner: AssignerApi): ErrorReporter = DefaultErrorReporter(assigner)
  }
}

/** Sink that discards reports — useful for tests that don't care about reporting. */
object NoopErrorReporter : ErrorReporter {
  override fun enqueue(report: AgentErrorReport) {}
  override fun close() {}
}

private class DefaultErrorReporter(
  private val assigner: AssignerApi,
) : ErrorReporter {
  companion object {
    private val log: Logger = LoggerFactory.getLogger(DefaultErrorReporter::class.java)
    private const val MAX_BUFFER_SIZE = 500
    private const val FLUSH_INTERVAL_MS = 2000L
    private const val CLOSE_TIMEOUT_MS = 3000L
  }

  private val lock = Any()
  private val buffer = mutableListOf<AgentErrorReport>()
  private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
  private val flushJob: Job = scope.launch {
    while (isActive) {
      delay(FLUSH_INTERVAL_MS)
      try {
        val drained = drain() ?: continue
        send(drained)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        log.debug("Error reporter flush loop failure: {}", e.message)
      }
    }
  }

  override fun enqueue(report: AgentErrorReport) {
    val overflow = synchronized(lock) {
      if (buffer.size >= MAX_BUFFER_SIZE) {
        // keep the earliest entries (determinism), drop the new one
        return@synchronized true
      }
      buffer.add(report)
      false
    }
    if (overflow) {
      log.debug("Error reporter buffer full (>= {}), dropping report", MAX_BUFFER_SIZE)
    }
  }

  override fun close() {
    flushJob.cancel()
    val remaining = drain()
    if (remaining != null) {
      runBlocking {
        withTimeoutOrNull(CLOSE_TIMEOUT_MS) {
          send(remaining)
        }
      }
    }
    scope.cancel()
  }

  private fun drain(): List<AgentErrorReport>? = synchronized(lock) {
    if (buffer.isEmpty()) null
    else {
      val snapshot = buffer.toList()
      buffer.clear()
      snapshot
    }
  }

  private suspend fun send(entries: List<AgentErrorReport>) {
    try {
      assigner.reportErrors(AgentErrorReportBatch(entries))
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      log.debug("Failed to ship error report batch of {} entries: {}", entries.size, e.message)
    }
  }
}
