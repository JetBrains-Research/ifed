package org.jetbrains.ifed.auth.agent

import com.google.auth.oauth2.GoogleCredentials
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.jwk.source.JWKSource
import com.nimbusds.jose.jwk.source.JWKSourceBuilder
import com.nimbusds.jose.proc.BadJOSEException
import com.nimbusds.jose.proc.JWSVerificationKeySelector
import com.nimbusds.jose.proc.SecurityContext
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.proc.DefaultJWTClaimsVerifier
import com.nimbusds.jwt.proc.DefaultJWTProcessor
import com.nimbusds.jwt.proc.JWTProcessor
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
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

private val log = LoggerFactory.getLogger("auth-agent")

private const val GCP_LOOKUP_URL = "https://apikeys.googleapis.com/v2/keys:lookupKey"
private const val AGENT_ID_HEADER = "X-Agent-Id"

internal data class CachedToken(val expiresAtMs: Long, val agentId: String)

internal class TokenCache {
  private val cache = ConcurrentHashMap<String, CachedToken>()

  fun get(key: String): String? {
    val entry = cache[key] ?: return null
    if (System.currentTimeMillis() >= entry.expiresAtMs) {
      cache.remove(key)
      return null
    }
    return entry.agentId
  }

  fun put(key: String, agentId: String, expiresAtMs: Long) {
    cache[key] = CachedToken(expiresAtMs, agentId)
  }
}

internal class ApiKeyCache(private val ttlMs: Long) {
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

internal fun looksLikeJwt(value: String): Boolean {
  val parts = value.split(".")
  return parts.size == 3 && parts.all { it.isNotEmpty() }
}

internal fun extractBearer(authHeader: String?): String? {
  if (authHeader.isNullOrBlank()) return null
  val prefix = "Bearer "
  if (!authHeader.startsWith(prefix, ignoreCase = true)) return null
  return authHeader.substring(prefix.length).trim().takeIf { it.isNotEmpty() }
}

internal fun deriveApiKeyAgentId(apiKey: String): String {
  val digest = MessageDigest.getInstance("SHA-256").digest(apiKey.toByteArray())
  val hex = digest.take(8).joinToString("") { "%02x".format(it) }
  return "apikey:$hex"
}

internal sealed class JwtResult {
  data class Ok(val agentId: String) : JwtResult()
  data class Err(val reason: String) : JwtResult()
}

internal class JwtValidator(
  private val processor: JWTProcessor<SecurityContext>,
  private val agentIdClaim: String,
  private val tokenCache: TokenCache,
  private val maxCacheTtlMs: Long,
) {
  fun validate(token: String): JwtResult {
    tokenCache.get(token)?.let { return JwtResult.Ok(it) }
    return try {
      val claims = processor.process(token, null)
      val agentId = claims.getStringClaim(agentIdClaim)
        ?: return JwtResult.Err("missing_claim:$agentIdClaim")
      val exp = claims.expirationTime
        ?: return JwtResult.Err("missing_claim:exp")
      val now = System.currentTimeMillis()
      val cacheUntil = minOf(now + maxCacheTtlMs, exp.time)
      if (cacheUntil > now) tokenCache.put(token, agentId, cacheUntil)
      JwtResult.Ok(agentId)
    } catch (e: BadJOSEException) {
      JwtResult.Err(e.message ?: "bad_jose")
    } catch (e: Exception) {
      log.warn("JWT processing error", e)
      JwtResult.Err("jwt_error")
    }
  }
}

internal fun buildJwtValidator(
  jwksUrl: String?,
  jwtIssuer: String?,
  jwtAudience: String?,
  agentIdClaim: String,
  jwksCacheTtlMs: Long,
  jwksRefreshIntervalMs: Long,
  tokenCache: TokenCache,
  maxCacheTtlMs: Long,
): JwtValidator? {
  if (jwksUrl.isNullOrBlank() || jwtIssuer.isNullOrBlank() || jwtAudience.isNullOrBlank()) {
    log.warn("JWT validation disabled: JWKS_URL/JWT_ISSUER/JWT_AUDIENCE not fully configured")
    return null
  }
  val jwkSource: JWKSource<SecurityContext> = JWKSourceBuilder.create<SecurityContext>(URL(jwksUrl))
    .cache(jwksCacheTtlMs, 30_000L)
    .refreshAheadCache(jwksRefreshIntervalMs, true)
    .rateLimited(false)
    .build()
  val keySelector = JWSVerificationKeySelector<SecurityContext>(JWSAlgorithm.RS256, jwkSource)
  val verifier = DefaultJWTClaimsVerifier<SecurityContext>(
    jwtAudience,
    JWTClaimsSet.Builder().issuer(jwtIssuer).build(),
    setOf("sub", "exp", "iat"),
  )
  val processor = DefaultJWTProcessor<SecurityContext>().apply {
    jwsKeySelector = keySelector
    jwtClaimsSetVerifier = verifier
  }
  return JwtValidator(processor, agentIdClaim, tokenCache, maxCacheTtlMs)
}

fun main() {
  val port = System.getenv("PORT")?.toIntOrNull() ?: 4184
  val jwksUrl = System.getenv("JWKS_URL")
  val jwtIssuer = System.getenv("JWT_ISSUER")
  val jwtAudience = System.getenv("JWT_AUDIENCE")
  val jwtAgentIdClaim = System.getenv("JWT_AGENT_ID_CLAIM") ?: "sub"
  val jwksCacheTtlMs = (System.getenv("JWKS_CACHE_TTL_SEC")?.toLongOrNull() ?: 3600L) * 1000
  val jwksRefreshIntervalMs = (System.getenv("JWKS_REFRESH_INTERVAL_SEC")?.toLongOrNull() ?: 900L) * 1000
  val tokenCacheTtlMs = (System.getenv("TOKEN_CACHE_TTL_SEC")?.toLongOrNull() ?: 300L) * 1000
  val apiKeyCacheTtlMs = (System.getenv("CACHE_TTL_SEC")?.toLongOrNull() ?: 300L) * 1000
  val apiKeyFallbackEnabled = System.getenv("API_KEY_FALLBACK_ENABLED")?.toBoolean() ?: true

  val tokenCache = TokenCache()
  val apiKeyCache = ApiKeyCache(apiKeyCacheTtlMs)
  val jwtValidator = buildJwtValidator(
    jwksUrl, jwtIssuer, jwtAudience, jwtAgentIdClaim,
    jwksCacheTtlMs, jwksRefreshIntervalMs, tokenCache, tokenCacheTtlMs,
  )

  val gcpCredentials: GoogleCredentials? = if (apiKeyFallbackEnabled) {
    runCatching {
      GoogleCredentials.getApplicationDefault()
        .createScoped("https://www.googleapis.com/auth/cloud-platform")
    }.onFailure {
      log.warn("Failed to load GCP credentials; API-key fallback disabled: {}", it.message)
    }.getOrNull()
  } else null

  val httpClient = HttpClient(CIO) { engine { requestTimeout = 5000 } }

  log.info(
    "Auth agent service starting on port {}: jwt={}, apiKeyFallback={}",
    port, jwtValidator != null, gcpCredentials != null,
  )

  embeddedServer(Netty, port = port) {
    routing {
      get("/ping") { call.respondText("OK") }

      route("{...}") {
        handle {
          val token = extractBearer(call.request.header(HttpHeaders.Authorization))
          if (token == null) {
            log.warn("auth_failed reason=missing_bearer remote={}", call.request.local.remoteAddress)
            call.respond(HttpStatusCode.Unauthorized, "Missing Bearer token")
            return@handle
          }

          if (looksLikeJwt(token)) {
            if (jwtValidator == null) {
              log.warn("auth_failed reason=jwt_not_configured")
              call.respond(HttpStatusCode.Unauthorized, "JWT validation not configured")
              return@handle
            }
            when (val result = jwtValidator.validate(token)) {
              is JwtResult.Ok -> {
                call.response.header(AGENT_ID_HEADER, result.agentId)
                call.respond(HttpStatusCode.OK)
              }
              is JwtResult.Err -> {
                log.warn("auth_failed reason={} remote={}", result.reason, call.request.local.remoteAddress)
                call.respond(HttpStatusCode.Unauthorized, "Invalid JWT")
              }
            }
            return@handle
          }

          if (gcpCredentials == null) {
            log.warn("auth_failed reason=apikey_fallback_disabled remote={}", call.request.local.remoteAddress)
            call.respond(HttpStatusCode.Unauthorized, "API-key authentication is disabled")
            return@handle
          }

          if (apiKeyCache.isValid(token) == true) {
            call.response.header(AGENT_ID_HEADER, deriveApiKeyAgentId(token))
            call.respond(HttpStatusCode.OK)
            return@handle
          }

          val valid = try {
            gcpCredentials.refreshIfExpired()
            val accessToken = gcpCredentials.accessToken.tokenValue
            val resp = httpClient.get(GCP_LOOKUP_URL) {
              parameter("keyString", token)
              header(HttpHeaders.Authorization, "Bearer $accessToken")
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
            apiKeyCache.put(token)
            call.response.header(AGENT_ID_HEADER, deriveApiKeyAgentId(token))
            call.respond(HttpStatusCode.OK)
          } else {
            log.warn("auth_failed reason=apikey_lookup_failed remote={}", call.request.local.remoteAddress)
            call.respond(HttpStatusCode.Unauthorized, "Invalid API key")
          }
        }
      }
    }
  }.start(wait = true)
}
