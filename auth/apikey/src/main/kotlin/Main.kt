package org.jetbrains.ifed.auth.apikey

import com.google.auth.oauth2.GoogleCredentials
import io.ktor.client.*
import io.ktor.client.engine.cio.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import org.jetbrains.ifed.common.serialize.jsonMapper
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap

private val log = LoggerFactory.getLogger("auth-apikey")

private const val GCP_LOOKUP_URL = "https://apikeys.googleapis.com/v2/keys:lookupKey"

private class KeyCache(private val ttlMs: Long) {
  private val cache = ConcurrentHashMap<String, Long>()

  fun isValid(key: String): Boolean? {
    val ts = cache[key] ?: return null
    if (System.currentTimeMillis() - ts > ttlMs) {
      cache.remove(key)
      return null
    }
    return true
  }

  fun put(key: String) {
    cache[key] = System.currentTimeMillis()
  }
}

private fun ApplicationCall.bearerToken(): String? {
  val header = request.header(HttpHeaders.Authorization) ?: return null
  return (header.removePrefix("Bearer ").takeIf { it != header }
    ?: header.removePrefix("ApiKey ").takeIf { it != header })
    ?.trim()?.ifEmpty { null }
}

fun main() {
  val port = System.getenv("PORT")?.toIntOrNull() ?: 4183
  val cacheTtlSec = System.getenv("IFED_CACHE_TTL_SEC")?.toLongOrNull() ?: 300L
  val cache = KeyCache(cacheTtlSec * 1000)

  val jwtValidator = System.getenv("IFED_AUTH_PROOF_KEY_SPEC")
    ?.takeIf { it.isNotEmpty() }?.let { JwtValidator(it) }

  // Session-token exchange: present the JBA id token once to /session/v1/create, then use the minted
  // (auto-refreshed) ifed session token on the assigner. Absent IFED_SESSION_SIGNING_KEY, the exchange
  // is disabled and /assigner/v2/* keeps accepting only the GCP API key. A malformed key disables the
  // exchange (503) but must NOT take down this service, which also gates all agent + log-ingest traffic.
  val sessionTokenService = try {
    SessionConfig.fromEnv()?.let { SessionTokenService(it) }
  } catch (e: Exception) {
    log.error("Failed to initialize session-token exchange from IFED_SESSION_SIGNING_KEY; " +
      "session endpoints will return 503. GCP API-key validation is unaffected.", e)
    null
  }
  val mapper = jsonMapper()

  val credentials = try {
    GoogleCredentials.getApplicationDefault()
      .createScoped("https://www.googleapis.com/auth/cloud-platform")
  } catch (e: Exception) {
    log.warn("GCP Application Default Credentials not available: {}", e.message)
    null
  }

  val httpClient = HttpClient(CIO) {
    engine { requestTimeout = 5000 }
  }

  suspend fun validateGcpApiKey(token: String): Boolean {
    cache.isValid(token)?.let { return it }
    if (credentials == null) return false
    return try {
      credentials.refreshIfExpired()
      val gcpToken = credentials.accessToken.tokenValue
      val resp = httpClient.get(GCP_LOOKUP_URL) {
        parameter("keyString", token)
        header(HttpHeaders.Authorization, "Bearer $gcpToken")
      }
      if (resp.status != HttpStatusCode.OK) {
        log.warn("GCP API key lookup returned {}: {}", resp.status, resp.bodyAsText())
      }
      (resp.status == HttpStatusCode.OK).also { if (it) cache.put(token) }
    } catch (e: Exception) {
      log.warn("GCP API key lookup error: {}", e.message)
      false
    }
  }

  log.info(
    "Auth API key service starting on port {} (cache TTL: {}s, jwt={}, session={})",
    port, cacheTtlSec, jwtValidator != null, sessionTokenService != null,
  )

  embeddedServer(Netty, port = port) {
    routing {
      get("/ping") {
        call.respondText("OK")
      }

      // Log ingest: GCP API key validation — unchanged from pre-branch behaviour.
      route("{...}") {
        handle {
          val headers = call.request.headers.entries().joinToString(", ") { "${it.key}=${it.value}" }
          log.info("Auth request: headers=[{}]", headers)
          val token = call.bearerToken() ?: run {
            call.respond(HttpStatusCode.Unauthorized, "Missing or invalid Authorization header")
            return@handle
          }
          if (validateGcpApiKey(token)) {
            call.respond(HttpStatusCode.OK)
          } else {
            log.warn("Invalid API key from {}", call.request.local.remoteAddress)
            call.respond(HttpStatusCode.Unauthorized, "Invalid API key")
          }
        }
      }

      // Hive agent API key: same GCP validation, separate endpoint.
      route("/auth/v1/apikey:validate") {
        handle {
          val token = call.bearerToken() ?: run {
            call.respond(HttpStatusCode.Unauthorized, "Missing or invalid Authorization header")
            return@handle
          }
          if (validateGcpApiKey(token)) {
            call.respond(HttpStatusCode.OK)
          } else {
            log.warn("Invalid API key from {}", call.request.local.remoteAddress)
            call.respond(HttpStatusCode.Unauthorized, "Invalid API key")
          }
        }
      }

      // Agent JWT: RS256 against well-known JWKS.
      route("/auth/v1/jwt:validate") {
        handle {
          val token = call.bearerToken() ?: run {
            call.respond(HttpStatusCode.Unauthorized, "Missing or invalid Authorization header")
            return@handle
          }
          if (jwtValidator != null && jwtValidator.validate(token)) {
            call.respond(HttpStatusCode.OK)
          } else {
            log.warn("JWT validation rejected from {}", call.request.local.remoteAddress)
            call.respond(HttpStatusCode.Unauthorized, "Invalid credential")
          }
        }
      }

      // Agent combined: ifed session token first, GCP API key fallback. Used by assigner-route.
      // NOTE: the raw JBA id token is deliberately NOT accepted here — the agent must exchange it for a
      // session token via /session/v1/create, where the JetBrains-employee gate is enforced. GCP API
      // keys remain valid for hive agents that have no JB license.
      route("/auth/v1/agent:validate") {
        handle {
          val token = call.bearerToken() ?: run {
            call.respond(HttpStatusCode.Unauthorized, "Missing or invalid Authorization header")
            return@handle
          }
          if (sessionTokenService != null && token.count { it == '.' } == 2 && sessionTokenService.validateAccessToken(token)) {
            call.respond(HttpStatusCode.OK)
            return@handle
          }
          if (validateGcpApiKey(token)) {
            call.respond(HttpStatusCode.OK)
          } else {
            log.warn("Auth rejected from {}", call.request.local.remoteAddress)
            call.respond(HttpStatusCode.Unauthorized, "Invalid credential")
          }
        }
      }

      // Session exchange: mint an ifed session token from a valid JBA id token, gated to JetBrains
      // employees. Called directly by the agent (routed through the gateway, not via forwardAuth).
      post("/session/v1/create") {
        if (sessionTokenService == null || jwtValidator == null) {
          call.respond(HttpStatusCode.ServiceUnavailable, "Session exchange is not configured")
          return@post
        }
        val idToken = call.bearerToken() ?: run {
          call.respond(HttpStatusCode.Unauthorized, "Missing or invalid Authorization header")
          return@post
        }
        val claims = jwtValidator.validateAndExtract(idToken) ?: run {
          log.warn("session:create rejected: invalid id token from {}", call.request.local.remoteAddress)
          call.respond(HttpStatusCode.Unauthorized, "Invalid id token")
          return@post
        }
        val email = claims.getStringClaim("email")
        if (!sessionTokenService.isAllowedEmail(email)) {
          log.warn("session:create denied: id token is not a JetBrains employee account")
          call.respond(HttpStatusCode.Forbidden, "Data collection is restricted to JetBrains employees")
          return@post
        }
        val userId = claims.getStringClaim("user_id")!! // guaranteed non-null by validateAndExtract
        val response = sessionTokenService.mint(userId, email!!) // isAllowedEmail rejects null email
        call.respondText(mapper.writeValueAsString(response), ContentType.Application.Json)
      }

      // Session refresh: exchange a valid ifed refresh token for a fresh access token (and rotated
      // refresh token). Re-checks the JetBrains-employee gate embedded in the refresh token.
      post("/session/v1/refresh") {
        if (sessionTokenService == null) {
          call.respond(HttpStatusCode.ServiceUnavailable, "Session exchange is not configured")
          return@post
        }
        val refreshToken = call.bearerToken() ?: run {
          call.respond(HttpStatusCode.Unauthorized, "Missing or invalid Authorization header")
          return@post
        }
        val identity = sessionTokenService.validateRefreshToken(refreshToken) ?: run {
          log.warn("session:refresh rejected from {}", call.request.local.remoteAddress)
          call.respond(HttpStatusCode.Unauthorized, "Invalid or expired refresh token")
          return@post
        }
        val response = sessionTokenService.mint(identity.userId, identity.email!!) // validateRefreshToken enforces employee email
        call.respondText(mapper.writeValueAsString(response), ContentType.Application.Json)
      }
    }
  }.start(wait = true)
}
