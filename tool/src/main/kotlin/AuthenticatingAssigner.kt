package org.jetbrains.ifed.tool

import io.ktor.http.*
import org.jetbrains.ifed.assigner.api.http.AssignerFleetApi
import org.jetbrains.ifed.assigner.api.http.FleetFilter
import org.jetbrains.ifed.assigner.api.http.FleetSnapshot
import org.jetbrains.ifed.assigner.client.AssignerClientException
import org.jetbrains.ifed.assigner.client.AssignerFleetClient

class AuthenticatingAssigner(val client: AssignerFleetClient, private val serverUrl: String) : AssignerFleetApi {
  override suspend fun browse(filter: FleetFilter, local: Boolean) = withAuth { it.browse(filter, local) }

  private suspend fun <T> withAuth(action: suspend (AssignerFleetApi) -> T): T {
    return try {
      action(client)
    } catch (e: AssignerClientException) {
      if (e.status != HttpStatusCode.Unauthorized) throw e
      client.token = Authenticator.getCredentials(serverUrl).idToken
      try {
        action(client)
      } catch (e2: AssignerClientException) {
        if (e2.status != HttpStatusCode.Unauthorized) throw e2
        client.token = Authenticator.forceReauthenticate(serverUrl).idToken
        action(client)
      }
    }
  }
}
