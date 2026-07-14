package org.jetbrains.ifed.tool

import io.ktor.http.*
import org.jetbrains.ifed.driver.api.http.ArtifactUploadResponse
import org.jetbrains.ifed.driver.api.http.DriverApi
import org.jetbrains.ifed.driver.api.http.FederatedTask
import org.jetbrains.ifed.driver.api.http.FederatedTaskStatus
import org.jetbrains.ifed.driver.api.http.RoundInputRequest
import org.jetbrains.ifed.driver.api.http.RoundStatusResponse
import org.jetbrains.ifed.driver.client.DriverClient
import org.jetbrains.ifed.driver.client.DriverClientException

class AuthenticatingDriver(
  private val client: DriverClient
) : DriverApi {

  override suspend fun createTask(task: FederatedTask): FederatedTaskStatus {
    return withAuth { it.createTask(task) }
  }

  override suspend fun getTaskStatus(taskId: String): FederatedTaskStatus {
    return withAuth { it.getTaskStatus(taskId) }
  }

  override suspend fun abortTask(taskId: String, force: Boolean): FederatedTaskStatus {
    return withAuth { it.abortTask(taskId, force) }
  }

  override suspend fun getUploads(targets: List<String>): ArtifactUploadResponse {
    return withAuth { it.getUploads(targets) }
  }

  // Interactive surface: `ifed run` drives interactive tasks against a deployment.
  override suspend fun submitRound(taskId: String, input: RoundInputRequest) {
    return withAuth { it.submitRound(taskId, input) }
  }

  override suspend fun getRound(taskId: String, iteration: Long): RoundStatusResponse {
    return withAuth { it.getRound(taskId, iteration) }
  }

  override suspend fun completeTask(taskId: String): FederatedTaskStatus {
    return withAuth { it.completeTask(taskId) }
  }

  private suspend fun <T> withAuth(action: suspend (DriverApi) -> T): T {
    return try {
      action(client)
    } catch (e: DriverClientException) {
      if (e.status != HttpStatusCode.Unauthorized) throw e
      client.token = Authenticator.getCredentials().idToken
      try {
        action(client)
      } catch (e2: DriverClientException) {
        if (e2.status != HttpStatusCode.Unauthorized) throw e2
        client.token = Authenticator.forceReauthenticate().idToken
        action(client)
      }
    }
  }
}
