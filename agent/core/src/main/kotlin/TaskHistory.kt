package org.jetbrains.ifed.agent.core

import org.jetbrains.ifed.dataset.api.Dataset

enum class TaskEventType { SUCCESS, FAILURE }

@Dataset("__history__", maxAgeHours = 24 * 7)
data class TaskEvent(
  val taskId: String,
  val iterationNumber: Long,
  val separationGroupKey: String,
  val separationIndex: Long,
  val iterationId: String,
  val type: TaskEventType,
)

interface TaskHistory : AutoCloseable {
  suspend fun append(event: TaskEvent)
  suspend fun lastIndexForGroup(group: String): Long?
  suspend fun hasFailure(iterId: String): Boolean
}
