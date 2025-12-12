package org.jetbrains.ifed.agent.core

data class TaskEvent(
  val taskId: String,
  val iterationNumber: Long,
)

interface TaskHistory : AutoCloseable {
  suspend fun append(event: TaskEvent)
  suspend fun findIteration(taskId: String): Long?
}
