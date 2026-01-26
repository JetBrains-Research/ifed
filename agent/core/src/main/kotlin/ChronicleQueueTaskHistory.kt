package org.jetbrains.ifed.agent.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.openhft.chronicle.queue.ChronicleQueue
import net.openhft.chronicle.queue.ExcerptAppender
import net.openhft.chronicle.queue.ExcerptTailer
import net.openhft.chronicle.wire.WireIn
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

class ChronicleQueueTaskHistory(queuePath: Path) : TaskHistory {

  private val queue: ChronicleQueue = ChronicleQueue.single(queuePath.toString())
  private val tailers = ConcurrentHashMap<Thread, ExcerptTailer>()
  private val appenders = ConcurrentHashMap<Thread, ExcerptAppender>()
  private val tailer = ThreadLocal.withInitial {
    queue.createTailer().also { tailers[Thread.currentThread()] = it }
  }
  private val appender = ThreadLocal.withInitial {
    queue.createAppender().also { appenders[Thread.currentThread()] = it }
  }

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

  override fun close() {
    tailers.values.forEach { runCatching { it.close() } }
    appenders.values.forEach { runCatching { it.close() } }
    tailers.clear()
    appenders.clear()
    queue.close()
  }
}
