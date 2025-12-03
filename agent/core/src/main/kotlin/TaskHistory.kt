package org.jetbrains.ifed.agent.core

data class TaskEvent(
  val taskId: String,
  val iterationNumber: Long,
)

class TaskHistory {
  suspend fun append(event: TaskEvent) {}
  suspend fun findIteration(taskId: String): Long? = null
}
