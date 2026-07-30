package org.jetbrains.ifed.driver.api.http

interface DriverApi {
  suspend fun createTask(task: FederatedTask): FederatedTaskStatus
  suspend fun getTaskStatus(taskId: String): FederatedTaskStatus
  suspend fun abortTask(taskId: String, force: Boolean): FederatedTaskStatus
  suspend fun getUploads(targets: List<String>): ArtifactUploadResponse
  suspend fun createIteration(taskId: String, spec: FederatedIterationSpec): FederatedIterationStatus
  suspend fun listIterations(taskId: String, from: Long, limit: Int): List<FederatedIterationStatus>
  suspend fun getIteration(taskId: String, iterationNumber: Long): FederatedIterationStatus
  suspend fun cancelIteration(taskId: String, iterationNumber: Long): FederatedIterationStatus
}
