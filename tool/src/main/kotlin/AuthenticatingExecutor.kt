package org.jetbrains.ifed.tool

import org.jetbrains.ifed.executor.api.Catalog
import org.jetbrains.ifed.executor.client.CatalogFetchException
import org.jetbrains.ifed.executor.client.ExecutorClient

/**
 * Fetches the catalog with a bearer token, refreshing once on 401.
 * Mirrors [AuthenticatingDriver]'s retry-on-unauthorized pattern.
 */
suspend fun fetchAuthenticatedCatalog(serverUrl: String): Catalog {
  return ExecutorClient(serverUrl).use { client ->
    client.token = Authenticator.getCredentials().idToken
    try {
      client.catalog()
    } catch (e: CatalogFetchException) {
      if (e.message?.contains("401") == true || e.message?.contains("Unauthorized") == true) {
        client.token = Authenticator.forceReauthenticate().idToken
        client.catalog()
      } else {
        throw e
      }
    }
  }
}
