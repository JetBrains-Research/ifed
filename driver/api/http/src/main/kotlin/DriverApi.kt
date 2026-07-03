package org.jetbrains.ifed.driver.api.http

interface DriverApi {
  suspend fun createTask(task: FederatedTask): FederatedTaskStatus
  suspend fun getTaskStatus(taskId: String): FederatedTaskStatus
  suspend fun abortTask(taskId: String, force: Boolean): FederatedTaskStatus
  suspend fun getUploads(targets: List<String>): ArtifactUploadResponse

  // Interactive-task surface. Default implementations throw so that
  // non-interactive DriverApi providers (simulator, test stubs) stay valid.

  /** Interactive tasks: submit the input for one iteration. */
  suspend fun submitRound(taskId: String, input: RoundInputRequest) {
    throw UnsupportedOperationException("Interactive tasks are not supported by this driver")
  }

  /** Interactive tasks: poll one iteration's finalized result. */
  suspend fun getRound(taskId: String, iteration: Long): RoundStatusResponse {
    throw UnsupportedOperationException("Interactive tasks are not supported by this driver")
  }

  /** Interactive tasks: finish cleanly with the last iteration's state. */
  suspend fun completeTask(taskId: String): FederatedTaskStatus {
    throw UnsupportedOperationException("Interactive tasks are not supported by this driver")
  }
}
