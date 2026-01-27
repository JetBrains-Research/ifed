package org.jetbrains.ifed.driver.api.http

import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec

interface DriverApi {
  suspend fun createTask(task: FederatedTask): FederatedTaskStatus
  suspend fun getTaskStatus(taskId: String): FederatedTaskStatus
  suspend fun getStorageConfig(): ArtifactStorageSpec // todo: get rid
  suspend fun getUploads(targets: List<String>): ArtifactUploadResponse
}
