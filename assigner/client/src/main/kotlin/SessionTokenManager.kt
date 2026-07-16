package org.jetbrains.ifed.assigner.client

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.jetbrains.ifed.assigner.api.http.AuthAgentApi
import org.jetbrains.ifed.assigner.api.http.SessionTokens
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.Instant

/**
 * Turns the short-lived JBA bootstrap token into a durable assigner credential.
 *
 * The JBA id token expires ~10 min after login and is never refreshed by the platform, so it cannot be
 * presented directly for the life of a long-running agent. This manager exchanges it **once** (via
 * [AuthAgentApi.createSession]) for an ifed session access token + refresh token, then keeps the access
 * token fresh with [AuthAgentApi.refreshSession] — proactively before expiry and reactively on a 401.
 * The id-token provider is only re-invoked to bootstrap or when the refresh token itself has died, which
 * requires the user to still be logged in (and still a JetBrains employee, enforced server-side).
 *
 * The HTTP is delegated to [AuthAgentApi]; this class only owns the token lifecycle. All transitions are
 * serialized by [mutex] so concurrent assigner requests trigger a single refresh (single-flight).
 */
internal class SessionTokenManager(
  private val authApi: AuthAgentApi,
  private val idTokenProvider: suspend () -> String?,
  // Injectable for tests; defaults to wall-clock.
  private val now: () -> Instant = Instant::now,
) {
  companion object {
    private val log = LoggerFactory.getLogger(SessionTokenManager::class.java)
    // Refresh this long before the access token actually expires, to absorb clock skew and request latency.
    private val EXPIRY_SKEW: Duration = Duration.ofSeconds(30)
  }

  private val mutex = Mutex()
  private var accessToken: String? = null
  private var refreshToken: String? = null
  private var accessExpiresAt: Instant = Instant.MIN

  /**
   * Returns a currently-valid session access token, bootstrapping or refreshing as needed. Returns
   * null when no id token is available (e.g. the user is not logged in) so the caller can send the
   * request unauthenticated — matching the pre-session behaviour and local auth-disabled setups.
   */
  suspend fun currentAccessToken(): String? {
    accessToken?.let { if (now().isBefore(accessExpiresAt)) return it }
    return mutex.withLock {
      // Re-check under the lock: another coroutine may have refreshed while we waited.
      accessToken?.let { if (now().isBefore(accessExpiresAt)) return it }
      renewLocked()
    }
  }

  /**
   * Signals that the assigner rejected the current access token (401). Drops it (keeping the refresh
   * token) so the next [currentAccessToken] mints a new one.
   */
  suspend fun onUnauthorized() {
    mutex.withLock {
      accessToken = null
      accessExpiresAt = Instant.MIN
    }
  }

  /** Must be called while holding [mutex]. Tries refresh first, then a fresh id-token bootstrap. */
  private suspend fun renewLocked(): String? {
    refreshToken?.let { token ->
      runCatching { authApi.refreshSession(token) }.getOrNull()?.let { return store(it) }
      log.info("Session refresh failed or expired; falling back to a fresh id-token exchange")
      refreshToken = null
    }
    val idToken = try {
      idTokenProvider()
    } catch (e: Exception) {
      log.warn("Failed to obtain the JBA id token for the session exchange", e)
      null
    }
    if (idToken == null) {
      log.warn("No id token available - the assigner request will be sent without a session credential")
      return null
    }
    return runCatching { authApi.createSession(idToken) }.getOrNull()?.let { store(it) }
      ?: run {
        log.warn("Session create failed - the assigner request will be sent without a session credential")
        null
      }
  }

  private fun store(tokens: SessionTokens): String {
    accessToken = tokens.accessToken
    refreshToken = tokens.refreshToken
    accessExpiresAt = now().plusSeconds(tokens.expiresInSeconds).minus(EXPIRY_SKEW)
    return tokens.accessToken
  }
}
