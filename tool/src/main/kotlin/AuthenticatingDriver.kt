package org.jetbrains.ifed.tool

import io.ktor.http.*
import org.jetbrains.ifed.driver.api.http.ArtifactUploadResponse
import org.jetbrains.ifed.driver.api.http.DriverApi
import org.jetbrains.ifed.driver.api.http.FederatedTask
import org.jetbrains.ifed.driver.api.http.FederatedTaskStatus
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

  override suspend fun getUploads(targets: List<String>): ArtifactUploadResponse {
    return withAuth { it.getUploads(targets) }
  }

  private suspend fun <T> withAuth(action: suspend (DriverApi) -> T): T {
    if (client.token == null) {
      client.token = Authenticator.getCredentials().idToken
    }
    return try {
      action(client)
    } catch (e: DriverClientException) {
      if (e.status == HttpStatusCode.Unauthorized) {
        client.token = Authenticator.forceReauthenticate().idToken
        action(client)
      } else {
        throw e
      }
    }
  }
}
