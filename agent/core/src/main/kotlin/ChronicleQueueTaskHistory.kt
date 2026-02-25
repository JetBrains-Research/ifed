package org.jetbrains.ifed.agent.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.openhft.chronicle.queue.ChronicleQueue
import net.openhft.chronicle.wire.WireIn
import net.openhft.chronicle.wire.WireOut
import org.slf4j.LoggerFactory.getLogger
import java.nio.file.Path

private fun WireOut.writeEvent(event: TaskEvent) {
  write("taskId").text(event.taskId)
  write("iterationNumber").int64(event.iterationNumber)
  write("iterationId").text(event.iterationId)
  write("type").text(event.type.name)
}

private fun WireIn.readEvent(): TaskEvent {
  val taskId = read("taskId").text() ?: ""
  val iterationNumber = read("iterationNumber").int64()
  val iterationId = read("iterationId").text() ?: ""
  val type = read("type").text()?.let { TaskEventType.valueOf(it) } ?: TaskEventType.SUCCESS
  return TaskEvent(
    taskId = taskId,
    iterationNumber = iterationNumber,
    iterationId = iterationId,
    type = type,
  )
}

class ChronicleQueueTaskHistory(queuePath: Path) : TaskHistory {
  companion object {
    private val log = getLogger(ChronicleQueueTaskHistory::class.java)
  }

  private val queue = ChronicleQueue.single(queuePath.toString())
  private val tailer = ThreadLocal.withInitial { queue.createTailer() }
  private val appender = ThreadLocal.withInitial { queue.createAppender() }

  init {
    queuePath.toFile().mkdirs()
  }

  override suspend fun append(event: TaskEvent): Unit = withContext(Dispatchers.IO) {
    appender.get().writeDocument { wire -> wire.writeEvent(event) }
  }

  override suspend fun findIteration(taskId: String): Long? = withContext(Dispatchers.IO) {
    var lastIteration: Long? = null
    val currentTailer = tailer.get()
    currentTailer.toStart()

    while (currentTailer.readDocument { wire ->
        val event = wire.readEvent()
        if (event.taskId == taskId) {
          lastIteration = event.iterationNumber
        }
      }) {
      // Continue reading
    }

    lastIteration
  }

  override suspend fun hasFailure(iterationId: String): Boolean = withContext(Dispatchers.IO) {
    val currentTailer = tailer.get()
    currentTailer.toStart()

    var found = false
    while (currentTailer.readDocument { wire ->
        val event = wire.readEvent()
        if (event.iterationId == iterationId && event.type == TaskEventType.FAILURE) {
          found = true
        }
      }) {
      if (found) break
    }

    found
  }

  override fun close() = try {
    queue.close()
  } catch (e: Exception) {
    log.warn("Failed to close ChronicleQueue", e)
  }
}
