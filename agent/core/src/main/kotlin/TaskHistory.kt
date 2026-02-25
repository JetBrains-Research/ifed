package org.jetbrains.ifed.agent.core

enum class TaskEventType { SUCCESS, FAILURE }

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
