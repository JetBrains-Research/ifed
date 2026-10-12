package org.jetbrains.ifed.tool

import io.ktor.http.*
import org.jetbrains.ifed.driver.api.http.ArtifactUploadResponse
import org.jetbrains.ifed.driver.api.http.FederatedTaskAttachment
import org.jetbrains.ifed.driver.api.http.DriverApi
import org.jetbrains.ifed.driver.api.http.FederatedIterationSpec
import org.jetbrains.ifed.driver.api.http.FederatedIterationStatus
import org.jetbrains.ifed.driver.api.http.FederatedTask
import org.jetbrains.ifed.driver.api.http.FederatedTaskStatus
import org.jetbrains.ifed.driver.client.DriverClient
import org.jetbrains.ifed.driver.client.DriverClientException

class AuthenticatingDriver(
  private val client: DriverClient,
  private val serverUrl: String,
) : DriverApi {

  override suspend fun createTask(task: FederatedTask, idempotencyKey: String?): FederatedTaskStatus {
    return withAuth { it.createTask(task, idempotencyKey) }
  }

  override suspend fun validateTask(task: FederatedTask) {
    withAuth { it.validateTask(task) }
  }

  override suspend fun getTaskAttachment(taskId: String): FederatedTaskAttachment =
    withAuth { it.getTaskAttachment(taskId) }

  override suspend fun getTaskStatus(taskId: String): FederatedTaskStatus {
    return withAuth { it.getTaskStatus(taskId) }
  }

  override suspend fun abortTask(taskId: String, force: Boolean): FederatedTaskStatus {
    return withAuth { it.abortTask(taskId, force) }
  }

  override suspend fun finishTask(taskId: String, afterIteration: Long): FederatedTaskStatus =
    withAuth { it.finishTask(taskId, afterIteration) }

  override suspend fun getUploads(targets: List<String>): ArtifactUploadResponse {
    return withAuth { it.getUploads(targets) }
  }

  override suspend fun createIteration(taskId: String, spec: FederatedIterationSpec): FederatedIterationStatus {
    return withAuth { it.createIteration(taskId, spec) }
  }

  override suspend fun listIterations(taskId: String, from: Long, limit: Int): List<FederatedIterationStatus> {
    return withAuth { it.listIterations(taskId, from, limit) }
  }

  override suspend fun getIteration(taskId: String, iterationNumber: Long): FederatedIterationStatus {
    return withAuth { it.getIteration(taskId, iterationNumber) }
  }

  override suspend fun cancelIteration(taskId: String, iterationNumber: Long): FederatedIterationStatus {
    return withAuth { it.cancelIteration(taskId, iterationNumber) }
  }

  private suspend fun <T> withAuth(action: suspend (DriverApi) -> T): T {
    return try {
      action(client)
    } catch (e: DriverClientException) {
      if (e.status != HttpStatusCode.Unauthorized) throw e
      client.token = Authenticator.getCredentials(serverUrl).idToken
      try {
        action(client)
      } catch (e2: DriverClientException) {
        if (e2.status != HttpStatusCode.Unauthorized) throw e2
        client.token = Authenticator.forceReauthenticate(serverUrl).idToken
        action(client)
      }
    }
  }
}
