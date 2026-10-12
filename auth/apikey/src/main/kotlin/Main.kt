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
private val loginJsonMapper = jsonMapper()

internal data class LoginConfig(val clientId: String, val clientSecret: String)

internal fun Routing.loginDiscoveryRoute(config: LoginConfig?) {
  get("/.well-known/ifed-login") {
    if (config == null) {
      call.respond(HttpStatusCode.NotFound)
    } else {
      call.response.header(HttpHeaders.CacheControl, "no-store")
      call.respondText(
        loginJsonMapper.writeValueAsString(mapOf(
          "provider" to "google_device",
          "client_id" to config.clientId,
          "client_secret" to config.clientSecret,
        )),
        ContentType.Application.Json,
      )
    }
  }
}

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

  // Session-token exchange: present the JBA token once to /auth/v1/session:create, then use the minted
  // (auto-refreshed) ifed session token on the assigner. Absent IFED_SESSION_SIGNING_KEY the exchange is
  // simply off (fromEnv returns null); a present-but-malformed key throws, failing startup fast so the
  // deploy rolls back (helm --atomic) rather than silently running with the employee gate disabled.
  val sessionTokenService = SessionConfig.fromEnv()?.let { SessionTokenService(it) }
  val mapper = jsonMapper()
  val loginClientId = System.getenv("IFED_LOGIN_CLIENT_ID")?.takeIf { it.isNotBlank() }
  val loginClientSecret = System.getenv("IFED_LOGIN_CLIENT_SECRET")?.takeIf { it.isNotBlank() }
  require((loginClientId == null) == (loginClientSecret == null)) {
    "IFED_LOGIN_CLIENT_ID and IFED_LOGIN_CLIENT_SECRET must be configured together"
  }
  val loginConfig = if (loginClientId != null && loginClientSecret != null) {
    LoginConfig(loginClientId, loginClientSecret)
  } else null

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

      loginDiscoveryRoute(loginConfig)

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

      // Session exchange: mint an ifed session token from a valid JBA token, gated to JetBrains
      // employees. Called directly by the agent (routed through the gateway, not via forwardAuth).
      post("/auth/v1/session:create") {
        if (sessionTokenService == null || jwtValidator == null) {
          call.respond(HttpStatusCode.ServiceUnavailable, "Session exchange is not configured")
          return@post
        }
        val idToken = call.bearerToken() ?: run {
          call.respond(HttpStatusCode.Unauthorized, "Missing or invalid Authorization header")
          return@post
        }
        val claims = jwtValidator.validateAndExtract(idToken) ?: run {
          log.warn("session:create rejected: invalid bootstrap token from {}", call.request.local.remoteAddress)
          call.respond(HttpStatusCode.Unauthorized, "Invalid token")
          return@post
        }
        val userId = resolveEmployeeIdentity(claims, sessionTokenService.allowedEmailDomain) ?: run {
          log.warn("session:create denied: not a JetBrains employee account")
          call.respond(HttpStatusCode.Forbidden, "Data collection is restricted to JetBrains employees")
          return@post
        }
        val response = sessionTokenService.mint(userId)
        call.respondText(mapper.writeValueAsString(response), ContentType.Application.Json)
      }

      // Session refresh: exchange a valid ifed refresh token for a fresh access token (and rotated
      // refresh token). Re-checks the JetBrains-employee gate embedded in the refresh token.
      post("/auth/v1/session:refresh") {
        if (sessionTokenService == null) {
          call.respond(HttpStatusCode.ServiceUnavailable, "Session exchange is not configured")
          return@post
        }
        val refreshToken = call.bearerToken() ?: run {
          call.respond(HttpStatusCode.Unauthorized, "Missing or invalid Authorization header")
          return@post
        }
        val userId = sessionTokenService.validateRefreshToken(refreshToken) ?: run {
          log.warn("session:refresh rejected from {}", call.request.local.remoteAddress)
          call.respond(HttpStatusCode.Unauthorized, "Invalid or expired refresh token")
          return@post
        }
        val response = sessionTokenService.mint(userId)
        call.respondText(mapper.writeValueAsString(response), ContentType.Application.Json)
      }
    }
  }.start(wait = true)
}
