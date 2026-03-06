package org.jetbrains.ifed.agent.core

import org.jetbrains.ifed.dataset.api.DatasetIdentity
import org.jetbrains.ifed.dataset.api.DatasetStorage
import org.jetbrains.ifed.dataset.api.RetentionPolicy
import org.jetbrains.ifed.dataset.facade.TypedDatasetWriterImpl
import org.jetbrains.ifed.dataset.facade.of

class TaskHistoryStorage(
  storage: DatasetStorage,
  retention: RetentionPolicy,
) : TaskHistory {
  companion object {
    val metadata = DatasetIdentity.of(TaskEvent::class)
  }

  private val writer = TypedDatasetWriterImpl(TaskEvent::class, storage, retention)
  private val reader = storage.openToRead(metadata.name, metadata.version)

  override suspend fun append(event: TaskEvent): Unit = writer.write(event)

  override suspend fun findIteration(taskId: String): Long? {
    var lastIteration: Long? = null
    for (record in reader.iterate()) {
      if (record.fields[TaskEvent::taskId.name] == taskId) {
        lastIteration = (record.fields[TaskEvent::iterationNumber.name] as? Number)?.toLong()
      }
    }
    return lastIteration
  }

  override suspend fun hasFailure(iterId: String) = reader.iterate().any {
    it.fields[TaskEvent::iterationId.name] == iterId && it.fields[TaskEvent::type.name] == TaskEventType.FAILURE.name
  }

  override fun close() {
    reader.close()
    writer.close()
  }
}
