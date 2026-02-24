package org.jetbrains.ifed.agent.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.openhft.chronicle.queue.ChronicleQueue
import net.openhft.chronicle.wire.WireIn
import org.slf4j.LoggerFactory.getLogger
import java.nio.file.Path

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
    appender.get().writeDocument { wire ->
      wire.write("taskId").text(event.taskId)
      wire.write("iterationNumber").int64(event.iterationNumber)
    }
  }

  override suspend fun findIteration(taskId: String): Long? = withContext(Dispatchers.IO) {
    var lastIteration: Long? = null
    val currentTailer = tailer.get()
    currentTailer.toStart()

    fun update(wire: WireIn) {
      val eventTaskId = wire.read("taskId").text()
      val iterationNumber = wire.read("iterationNumber").int64()
      if (eventTaskId == taskId) {
        lastIteration = iterationNumber
      }
    }

    while (currentTailer.readDocument { update(it) }) {
      // Continue reading
    }

    lastIteration
  }

  override fun close() = try {
    queue.close()
  } catch (e: Exception) {
    log.warn("Failed to close ChronicleQueue", e)
  }
}
