package org.jetbrains.ifed.driver.api.http

/** Header a client sends on create-task so a retry of it is not a second task. */
const val IDEMPOTENCY_KEY_HEADER = "Idempotency-Key"

interface DriverApi {
  /** [idempotencyKey] makes a retried create land on the task the first attempt made, instead of a second one. */
  suspend fun createTask(task: FederatedTask, idempotencyKey: String? = null): FederatedTaskStatus
  /** Runs the submission checks without creating anything, so a client can fail before it compiles. */
  suspend fun validateTask(task: FederatedTask)
  suspend fun getTaskAttachment(taskId: String): FederatedTaskAttachment
  suspend fun getTaskStatus(taskId: String): FederatedTaskStatus
  suspend fun abortTask(taskId: String, force: Boolean): FederatedTaskStatus
  suspend fun finishTask(taskId: String, afterIteration: Long): FederatedTaskStatus
  suspend fun getUploads(targets: List<String>): ArtifactUploadResponse
  suspend fun createIteration(taskId: String, spec: FederatedIterationSpec): FederatedIterationStatus
  suspend fun listIterations(taskId: String, from: Long, limit: Int): List<FederatedIterationStatus>
  suspend fun getIteration(taskId: String, iterationNumber: Long): FederatedIterationStatus
  suspend fun cancelIteration(taskId: String, iterationNumber: Long): FederatedIterationStatus
}
