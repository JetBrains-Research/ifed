package org.jetbrains.ifed.agent.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.dataset.api.DatasetMetadata
import org.jetbrains.ifed.dataset.api.DatasetRecord
import org.jetbrains.ifed.dataset.api.DatasetStorage
import org.jetbrains.ifed.dataset.api.RetentionPolicy
import org.slf4j.LoggerFactory

class DatasetStorageTaskHistory(
  storage: DatasetStorage,
  retention: RetentionPolicy,
) : TaskHistory {
  companion object {
    private val log = LoggerFactory.getLogger(DatasetStorageTaskHistory::class.java)
    const val DATASET_NAME = "__history__"
    private const val FIELD_TASK_ID = "taskId"
    private const val FIELD_ITERATION_NUMBER = "iterationNumber"
    private const val FIELD_ITERATION_ID = "iterationId"
    private const val FIELD_TYPE = "type"
    val HISTORY_METADATA = DatasetMetadata.of(
      name = DATASET_NAME,
      fields = mapOf(
        FIELD_TASK_ID to "kotlin.String",
        FIELD_ITERATION_NUMBER to "kotlin.Long",
        FIELD_ITERATION_ID to "kotlin.String",
        FIELD_TYPE to "kotlin.String",
      ),
    )
  }

  private val writer = storage.openToWrite(HISTORY_METADATA, retention)
  private val reader = storage.openToRead(DATASET_NAME, HISTORY_METADATA.version)

  override suspend fun append(event: TaskEvent): Unit = withContext(Dispatchers.IO) {
    writer.write(
      DatasetRecord(
        mapOf(
          FIELD_TASK_ID to event.taskId,
          FIELD_ITERATION_NUMBER to event.iterationNumber,
          FIELD_ITERATION_ID to event.iterationId,
          FIELD_TYPE to event.type.name,
        )
      )
    )
  }

  override suspend fun findIteration(taskId: String): Long? = withContext(Dispatchers.IO) {
    var lastIteration: Long? = null
    for (record in reader.iterate()) {
      if (record.fields[FIELD_TASK_ID] == taskId) {
        lastIteration = (record.fields[FIELD_ITERATION_NUMBER] as? Number)?.toLong()
      }
    }
    lastIteration
  }

  override suspend fun hasFailure(iterationId: String): Boolean = withContext(Dispatchers.IO) {
    reader.iterate().any { record ->
      record.fields[FIELD_ITERATION_ID] == iterationId && record.fields[FIELD_TYPE] == TaskEventType.FAILURE.name
    }
  }

  override fun close() {
    try {
      reader.close()
    } catch (e: Exception) {
      log.warn("Failed to close history reader", e)
    }
    try {
      writer.close()
    } catch (e: Exception) {
      log.warn("Failed to close history writer", e)
    }
  }
}
