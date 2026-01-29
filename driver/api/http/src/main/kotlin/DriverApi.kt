package org.jetbrains.ifed.driver.api.http

interface DriverApi {
  suspend fun createTask(task: FederatedTask): FederatedTaskStatus
  suspend fun getTaskStatus(taskId: String): FederatedTaskStatus
  suspend fun getUploads(targets: List<String>): ArtifactUploadResponse
}
