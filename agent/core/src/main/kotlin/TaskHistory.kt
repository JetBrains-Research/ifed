package org.jetbrains.ifed.agent.core

import org.jetbrains.ifed.dataset.api.Dataset

enum class TaskEventType { SUCCESS, FAILURE }

@Dataset("__history__")
data class TaskEvent(
  val taskId: String,
  val iterationNumber: Long,
  val iterationId: String,
  val type: TaskEventType,
)

interface TaskHistory : AutoCloseable {
  suspend fun append(event: TaskEvent)
  suspend fun findIteration(taskId: String): Long?
  suspend fun hasFailure(iterationId: String): Boolean
}
