package org.jetbrains.ifed.agent.core

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.jetbrains.ifed.dataset.api.DatasetIdentity
import org.jetbrains.ifed.dataset.api.DatasetEnumValue
import org.jetbrains.ifed.dataset.api.DatasetStorage
import org.jetbrains.ifed.dataset.api.RetentionPolicy
import org.jetbrains.ifed.dataset.common.TypedDatasetWriterImpl
import org.jetbrains.ifed.dataset.common.of

class TaskHistoryStorage(
  storage: DatasetStorage,
  retention: RetentionPolicy,
) : TaskHistory {
  companion object {
    val metadata = DatasetIdentity.of(TaskEvent::class)
  }

  private val writer = TypedDatasetWriterImpl(TaskEvent::class, storage, retention)
  private val reader = storage.openToRead(metadata)

  private val mutex = Mutex()

  // taskId -> last iteration number
  private val lastIterationByTask = HashMap<String, Long>()
  // iterationId set of failures
  private val failedIterations = HashSet<String>()

  init {
    runBlocking {
      for (record in reader.iterate()) {
        val taskId = record.fields[TaskEvent::taskId.name] as? String ?: continue
        val iterationNumber = (record.fields[TaskEvent::iterationNumber.name] as? Number)?.toLong()
        if (iterationNumber != null) {
          lastIterationByTask[taskId] = iterationNumber
        }
        val type = record.fields[TaskEvent::type.name] as? DatasetEnumValue
        if (type?.name == TaskEventType.FAILURE.name) {
          val iterId = record.fields[TaskEvent::iterationId.name] as? String
          if (iterId != null) {
            failedIterations.add(iterId)
          }
        }
      }
    }
  }

  // one round launches a coroutine per task against this shared instance, so the append must be one atom
  override suspend fun append(event: TaskEvent) {
    mutex.withLock {
      writer.write(event)
      lastIterationByTask[event.taskId] = event.iterationNumber
      if (event.type == TaskEventType.FAILURE) {
        failedIterations.add(event.iterationId)
      }
    }
  }

  override suspend fun findIteration(taskId: String): Long? = mutex.withLock { lastIterationByTask[taskId] }

  override suspend fun hasFailure(iterId: String) = mutex.withLock { iterId in failedIterations }

  override fun close() {
    reader.close()
    writer.close()
  }
}
