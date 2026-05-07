package org.jetbrains.ifed.tool

import org.jetbrains.ifed.executor.api.Catalog
import org.jetbrains.ifed.executor.client.CatalogFetchException
import org.jetbrains.ifed.executor.client.ExecutorClient

/**
 * Fetches the catalog, only attaching a bearer token if the server demands it.
 *
 * Tries unauthenticated first; on a 401/Unauthorized response, attaches a fresh
 * bearer token and retries. This avoids forcing an OAuth round-trip for servers
 * that don't require auth (local Simulator, dev/test fakes), while still
 * supporting the prod/stgn api-gate which mandates a token.
 */
suspend fun fetchAuthenticatedCatalog(serverUrl: String): Catalog {
  return ExecutorClient(serverUrl).use { client ->
    try {
      client.catalog()
    } catch (e: CatalogFetchException) {
      if (e.message?.contains("401") == true || e.message?.contains("Unauthorized") == true) {
        client.token = Authenticator.getCredentials().idToken
        try {
          client.catalog()
        } catch (e2: CatalogFetchException) {
          if (e2.message?.contains("401") == true || e2.message?.contains("Unauthorized") == true) {
            client.token = Authenticator.forceReauthenticate().idToken
            client.catalog()
          } else {
            throw e2
          }
        }
      } else {
        throw e
      }
    }
  }
}
