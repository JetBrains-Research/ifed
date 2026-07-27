package org.jetbrains.ifed.driver.api.http

// Local/CLI scope; a caller with no resolvable principal is only reachable when fail-open (sim).
const val DEFAULT_PRINCIPAL = "local"

// Server-side principal-aware ops; DriverApi (wire contract) stays untouched, principal is a server concern.
interface ScopedDriver {
  suspend fun createTask(task: FederatedTask, principal: String): FederatedTaskStatus
  suspend fun getTaskStatus(taskId: String, principal: String): FederatedTaskStatus
  suspend fun abortTask(taskId: String, force: Boolean, principal: String): FederatedTaskStatus
  suspend fun getUploads(targets: List<String>, principal: String): ArtifactUploadResponse
}
