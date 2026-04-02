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

fun main() {
  val port = System.getenv("PORT")?.toIntOrNull() ?: 4183
  val cacheTtlSec = System.getenv("CACHE_TTL_SEC")?.toLongOrNull() ?: 300L
  val cache = KeyCache(cacheTtlSec * 1000)

  val credentials = GoogleCredentials.getApplicationDefault()
    .createScoped("https://www.googleapis.com/auth/cloud-platform")

  val httpClient = HttpClient(CIO) {
    engine { requestTimeout = 5000 }
  }

  log.info("Auth API key service starting on port {} (cache TTL: {}s)", port, cacheTtlSec)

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
          val apiKey = authHeader?.removePrefix("Bearer ")?.takeIf { it != authHeader || authHeader.startsWith("Bearer ") }
            ?: authHeader?.removePrefix("ApiKey ")?.takeIf { it != authHeader || authHeader.startsWith("ApiKey ") }
          if (apiKey.isNullOrBlank()) {
            call.respond(HttpStatusCode.Unauthorized, "Missing or invalid Authorization header")
            return@handle
          }

          val cached = cache.isValid(apiKey)
          if (cached == true) {
            call.respond(HttpStatusCode.OK)
            return@handle
          }

          val valid = try {
            credentials.refreshIfExpired()
            val token = credentials.accessToken.tokenValue
            val resp = httpClient.get(GCP_LOOKUP_URL) {
              parameter("keyString", apiKey)
              header(HttpHeaders.Authorization, "Bearer $token")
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
            cache.put(apiKey)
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
