package org.jetbrains.ifed.auth.apikey

import com.google.auth.oauth2.GoogleCredentials
import com.nimbusds.jose.crypto.RSASSAVerifier
import com.nimbusds.jose.jwk.JWKMatcher
import com.nimbusds.jose.jwk.JWKSelector
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.source.JWKSource
import com.nimbusds.jose.jwk.source.JWKSourceBuilder
import com.nimbusds.jose.proc.SecurityContext
import java.net.URL
import com.nimbusds.jwt.SignedJWT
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

private class JwtValidator(proofKeySpec: String) {
  private val jwkSource: JWKSource<SecurityContext>?
  private val staticKey: RSAKey?

  init {
    if (proofKeySpec.startsWith("https://")) {
      jwkSource = JWKSourceBuilder.create<SecurityContext>(URL(proofKeySpec)).build()
      staticKey = null
    } else {
      jwkSource = null
      staticKey = RSAKey.parseFromPEMEncodedObjects(proofKeySpec) as RSAKey
    }
  }

  fun validate(token: String): Boolean {
    return try {
      val jwt = SignedJWT.parse(token)
      val key: RSAKey = if (jwkSource != null) {
        val selector = JWKSelector(JWKMatcher.Builder().keyID(jwt.header.keyID).build())
        jwkSource.get(selector, null)?.filterIsInstance<RSAKey>()?.firstOrNull() ?: return false
      } else {
        staticKey!!
      }
      if (!jwt.verify(RSASSAVerifier(key.toRSAPublicKey()))) return false
      val claims = jwt.jwtClaimsSet
      val audience = claims.audience
      if ("ide" !in audience && "toolbox" !in audience) return false
      claims.getStringClaim("user_id") != null
    } catch (e: Exception) {
      log.debug("JWT validation failed: ${e.message}")
      false
    }
  }
}

fun main() {
  val port = System.getenv("PORT")?.toIntOrNull() ?: 4183
  val cacheTtlSec = System.getenv("CACHE_TTL_SEC")?.toLongOrNull() ?: 300L
  val cache = KeyCache(cacheTtlSec * 1000)

  val apiKeys = System.getenv("AUTH_API_KEYS")
    ?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet()
    ?: emptySet()
  val jwtValidator = System.getenv("AUTH_PROOF_KEY_SPEC")
    ?.takeIf { it.isNotEmpty() }?.let { JwtValidator(it) }

  val credentials = GoogleCredentials.getApplicationDefault()
    .createScoped("https://www.googleapis.com/auth/cloud-platform")

  val httpClient = HttpClient(CIO) {
    engine { requestTimeout = 5000 }
  }

  log.info(
    "Auth API key service starting on port {} (cache TTL: {}s, apiKeys={}, jwt={})",
    port, cacheTtlSec, apiKeys.size, jwtValidator != null,
  )

  embeddedServer(Netty, port = port) {
    routing {
      get("/ping") {
        call.respondText("OK")
      }

      route("{...}") {
        handle {
          val headers = call.request.headers.entries().joinToString(", ") { "${it.key}=${it.value}" }
          log.info("Auth request: headers=[{}]", headers)
          val authHeader = call.request.header("Authorization")
          val token = authHeader?.removePrefix("Bearer ")?.takeIf { it != authHeader || authHeader.startsWith("Bearer ") }
            ?: authHeader?.removePrefix("ApiKey ")?.takeIf { it != authHeader || authHeader.startsWith("ApiKey ") }
          if (token.isNullOrBlank()) {
            call.respond(HttpStatusCode.Unauthorized, "Missing or invalid Authorization header")
            return@handle
          }

          // Fast path: simple API key for hive agents (no crypto, no network).
          if (token in apiKeys) {
            call.respond(HttpStatusCode.OK)
            return@handle
          }

          // JB JWT: RS256 against well-known JWKS. Keys are cached by RemoteJWKSet.
          if (jwtValidator != null && token.count { it == '.' } == 2) {
            if (jwtValidator.validate(token)) {
              call.respond(HttpStatusCode.OK)
              return@handle
            }
            log.warn("JWT validation rejected from {}", call.request.local.remoteAddress)
            call.respond(HttpStatusCode.Unauthorized, "Invalid credential")
            return@handle
          }

          // GCP API key lookup (log ingest path).
          val cached = cache.isValid(token)
          if (cached == true) {
            call.respond(HttpStatusCode.OK)
            return@handle
          }

          val valid = try {
            credentials.refreshIfExpired()
            val gcpToken = credentials.accessToken.tokenValue
            val resp = httpClient.get(GCP_LOOKUP_URL) {
              parameter("keyString", token)
              header(HttpHeaders.Authorization, "Bearer $gcpToken")
            }
            if (resp.status != HttpStatusCode.OK) {
              val body = resp.bodyAsText()
              log.warn("GCP API key lookup returned {}: {}", resp.status, body)
            }
            resp.status == HttpStatusCode.OK
          } catch (e: Exception) {
            log.warn("GCP API key lookup error: {}", e.message)
            false
          }

          if (valid) {
            cache.put(token)
            call.respond(HttpStatusCode.OK)
          } else {
            log.warn("Invalid API key from {}", call.request.local.remoteAddress)
            call.respond(HttpStatusCode.Unauthorized, "Invalid API key")
          }
        }
      }
    }
  }.start(wait = true)
}
