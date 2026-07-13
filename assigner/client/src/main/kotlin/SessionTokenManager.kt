package org.jetbrains.ifed.assigner.client

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import io.ktor.client.*
import io.ktor.client.call.*
import io.ktor.client.engine.cio.*
import io.ktor.client.plugins.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.serialization.jackson.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.Instant

/** JSON returned by the assigner session endpoints. Kept local to avoid coupling the agent to the server module. */
internal data class SessionTokenResponse(
  val accessToken: String,
  val refreshToken: String,
  val expiresInSeconds: Long,
)

/**
 * Turns the short-lived JBA **id token** into a durable assigner credential.
 *
 * The id token expires ~10 min after login and is never refreshed by the platform, so it cannot be
 * presented directly for the life of a long-running agent. This manager exchanges it **once** (via
 * `POST /session/v1/create`) for an ifed session access token + refresh token, then keeps the access
 * token fresh with `POST /session/v1/refresh` — proactively before expiry and reactively on a 401.
 * The id-token provider is only re-invoked to bootstrap or when the refresh token itself has died,
 * which requires the user to still be logged in (and still a JetBrains employee, enforced server-side).
 *
 * All token transitions are serialized by [mutex] so concurrent assigner requests trigger a single
 * refresh (single-flight) rather than a stampede.
 */
internal class SessionTokenManager(
  private val endpoint: String,
  private val idTokenProvider: suspend () -> String?,
  // Injectable for tests; defaults to wall-clock.
  private val now: () -> Instant = Instant::now,
  // Injectable for tests; defaults to a CIO client with JSON content negotiation.
  private val client: HttpClient = defaultClient(),
) {
  companion object {
    private val log = LoggerFactory.getLogger(SessionTokenManager::class.java)
    // Refresh this long before the access token actually expires, to absorb clock skew and request latency.
    private val EXPIRY_SKEW: Duration = Duration.ofSeconds(30)

    fun defaultClient(): HttpClient = HttpClient(CIO) {
      install(ContentNegotiation) {
        jackson {
          registerKotlinModule()
          configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
        }
      }
      install(HttpTimeout) {
        requestTimeoutMillis = 30000
        connectTimeoutMillis = 5000
        socketTimeoutMillis = 30000
      }
    }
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
      exchange("/session/v1/refresh", token)?.let { return store(it) }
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
    return exchange("/session/v1/create", idToken)?.let { store(it) }
      ?: run {
        log.warn("Session create failed - the assigner request will be sent without a session credential")
        null
      }
  }

  private fun store(response: SessionTokenResponse): String {
    accessToken = response.accessToken
    refreshToken = response.refreshToken
    accessExpiresAt = now().plusSeconds(response.expiresInSeconds).minus(EXPIRY_SKEW)
    return response.accessToken
  }

  /** POSTs to a session endpoint with the given bearer credential; returns the minted tokens or null on failure. */
  private suspend fun exchange(path: String, bearer: String): SessionTokenResponse? {
    return try {
      val response = client.post("$endpoint$path") {
        header(HttpHeaders.Authorization, "Bearer $bearer")
      }
      if (!response.status.isSuccess()) {
        log.warn("Session endpoint {} returned {}: {}", path, response.status, response.bodyAsText().take(200))
        return null
      }
      response.body<SessionTokenResponse>()
    } catch (e: Exception) {
      log.warn("Session endpoint {} request failed: {}", path, e.message)
      null
    }
  }
}
