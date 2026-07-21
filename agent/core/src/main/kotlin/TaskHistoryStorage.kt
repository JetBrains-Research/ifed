package org.jetbrains.ifed.agent.core

import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.dataset.api.DatasetIdentity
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

  // separation group -> last effective index recorded (the assign guard keeps these monotonic)
  private val indexByGroup = HashMap<String, Long>()
  // iterationId set of failures
  private val failedIterations = HashSet<String>()

  init {
    runBlocking {
      for (record in reader.iterate()) {
        val group = record.fields[TaskEvent::separationGroupKey.name] as? String
        val idx = (record.fields[TaskEvent::separationIndex.name] as? Number)?.toLong()
        if (group != null && idx != null) {
          indexByGroup[group] = idx
        }
        val type = record.fields[TaskEvent::type.name] as? String
        if (type == TaskEventType.FAILURE.name) {
          val iterId = record.fields[TaskEvent::iterationId.name] as? String
          if (iterId != null) {
            failedIterations.add(iterId)
          }
        }
      }
    }
  }

  override suspend fun append(event: TaskEvent) {
    writer.write(event)
    indexByGroup[event.separationGroupKey] = event.separationIndex
    if (event.type == TaskEventType.FAILURE) {
      failedIterations.add(event.iterationId)
    }
  }

  override suspend fun lastIndexForGroup(group: String): Long? = indexByGroup[group]

  override suspend fun hasFailure(iterId: String) = iterId in failedIterations

  override fun close() {
    reader.close()
    writer.close()
  }
}
