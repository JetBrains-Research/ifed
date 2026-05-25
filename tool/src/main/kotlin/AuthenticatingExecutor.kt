package org.jetbrains.ifed.tool

import io.ktor.http.*
import org.jetbrains.ifed.executor.api.ExecutorApi
import org.jetbrains.ifed.executor.client.ExecutorClient
import org.jetbrains.ifed.executor.client.ExecutorClientException

/**
 * Fetches the catalog, only attaching a bearer token if the server demands it.
 *
 * Tries unauthenticated first; on a 401/Unauthorized response, attaches a fresh
 * bearer token and retries. This avoids forcing an OAuth round-trip for servers
 * that don't require auth (local Simulator, dev/test fakes), while still
 * supporting the prod/stgn api-gate which mandates a token.
 */

class AuthenticatingExecutor(val client: ExecutorClient) : ExecutorApi {
  override suspend fun catalog() = withAuth { it.catalog() }

  private suspend fun <T> withAuth(action: suspend (ExecutorApi) -> T): T {
    return try {
      action(client)
    } catch (e: ExecutorClientException) {
      if (e.status != HttpStatusCode.Unauthorized) throw e
      client.token = Authenticator.getCredentials().idToken
      try {
        action(client)
      } catch (e2: ExecutorClientException) {
        if (e2.status != HttpStatusCode.Unauthorized) throw e2
        client.token = Authenticator.forceReauthenticate().idToken
        action(client)
      }
    }
  }
}
