package org.jetbrains.ifed.assigner.client

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import org.jetbrains.ifed.common.serialize.jsonMapper
import io.ktor.client.*
import io.ktor.client.call.*
import io.ktor.client.engine.cio.*
import io.ktor.client.plugins.*
import io.ktor.client.plugins.api.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.serialization.jackson.*
import kotlinx.coroutines.delay
import org.jetbrains.ifed.assigner.api.http.*
import org.jetbrains.ifed.common.serialize.durationModule
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * @param auth the auth-session API used to exchange the JBA token for a refreshable ifed session token.
 *   Combined with [idTokenProvider] to authenticate requests; typically an [AuthAgentClient].
 * @param idTokenProvider supplies a short-lived JBA token (id or OAuth access token) that [auth]
 *   exchanges (once, then refreshes) for an ifed session token. Used by embedders like the IDE plugin.
 * @param staticToken an already-usable bearer credential (GCP API key or a pre-minted token) sent
 *   as-is on every request. Used by the CLI `--access-token` / `IFED_ACCESS_TOKEN` and hive agents.
 *   The session path ([auth] + [idTokenProvider]) takes precedence when both are set.
 */
class AssignerClient(
  private val endpoint: String,
  private val logApiKey: String? = null,
  private val auth: AuthAgentApi? = null,
  private val idTokenProvider: (suspend () -> String?)? = null,
  private val staticToken: String? = null,
) : AssignerAgentApi {
  companion object {
    private val log: Logger = LoggerFactory.getLogger(AssignerClient::class.java)
    private val mapper = jsonMapper()
  }

  // Exchanges the supplied JBA token for a refreshable ifed session token via [auth]. Null when only a
  // static token (or no credential) was configured.
  private val sessionManager =
    if (auth != null && idTokenProvider != null) SessionTokenManager(auth, idTokenProvider) else null

  private val client = HttpClient(CIO) {
    install(ContentNegotiation) {
      jackson {
        registerKotlinModule()
        registerModule(durationModule)
        configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
      }
    }

    install(HttpTimeout) {
      requestTimeoutMillis = 660000
      connectTimeoutMillis = 5000
      socketTimeoutMillis = 660000
    }

    val manager = sessionManager
    val fixedToken = staticToken
    if (manager != null || fixedToken != null) {
      install(createClientPlugin("JbfAuth") {
        onRequest { request, _ ->
          // Prefer the auto-refreshed session token (id-token embedders); otherwise send the static
          // token as-is. A null result (no login) skips the header.
          val token = manager?.currentAccessToken() ?: fixedToken
          token?.let { request.header(HttpHeaders.Authorization, "Bearer $it") }
        }
      })
    }

    engine {
      pipelining = false
    }
  }

  private suspend fun <T> retryWithBackoff(
    maxRetries: Int = 5,
    initialDelay: Duration = 1.seconds,
    maxDelay: Duration = 30.seconds,
    operation: suspend () -> T
  ): T {
    var currentDelay = initialDelay
    var lastException: Exception? = null

    repeat(maxRetries) { attempt ->
      try {
        return operation()
      } catch (e: Exception) {
        lastException = e
        // A 401 means the session token was rejected (e.g. expired between refreshes); drop it so
        // the next attempt re-mints a fresh one from the refresh/id token.
        if (e is AssignerClientException && e.status == HttpStatusCode.Unauthorized) {
          sessionManager?.onUnauthorized()
        }
        if (attempt < maxRetries - 1) {
          log.warn("Connection attempt ${attempt + 1} failed: ${e.message}. Retrying in $currentDelay...")
          delay(currentDelay)
          currentDelay = minOf(currentDelay * 2, maxDelay)
        } else {
          log.warn("Connection attempt ${attempt + 1} failed: ${e.message}. Giving up.", e)
        }
      }
    }

    log.warn("All $maxRetries connection attempts failed")
    throw lastException ?: RuntimeException("Connection failed after $maxRetries attempts")
  }

  override suspend fun assign(request: AgentTaskRequest): AgentAssignment {
    return retryWithBackoff {
      val url = "$endpoint/assigner/v2/task:request"
      log.debug("POST {} body={}", url, mapper.writeValueAsString(request))
      val response = client.post(url) {
        contentType(ContentType.Application.Json)
        setBody(request)
      }
      response.bodyOrThrow<AgentAssignment>("assign")
    }
  }

  override suspend fun propose(proposal: AgentProposal): AgentProposalDecision {
    return retryWithBackoff {
      val url = "$endpoint/assigner/v2/task:propose"
      log.debug("POST {} body={}", url, mapper.writeValueAsString(proposal))
      val response = client.post(url) {
        contentType(ContentType.Application.Json)
        setBody(proposal)
      }
      response.bodyOrThrow<AgentProposalDecision>("propose")
    }
  }

  override suspend fun submit(result: AgentSubmission): Boolean {
    return retryWithBackoff {
      val url = "$endpoint/assigner/v2/task:submit"
      log.debug("POST {} body={}", url, mapper.writeValueAsString(result))
      val response = client.post(url) {
        contentType(ContentType.Application.Json)
        setBody(result)
      }
      if (!response.status.isSuccess()) {
        val errorBody = response.bodyAsText()
        throw AssignerClientException(response.status, errorBody)
      }
      log.debug("submit response: {}", response.status)
      true
    }
  }

  override suspend fun resolveDependencies(request: DependencyResolveRequest): DependencyResolveResponse {
    return retryWithBackoff {
      val url = "$endpoint/assigner/v2/dependency:resolve"
      log.debug("POST {} body={}", url, mapper.writeValueAsString(request))
      val response = client.post(url) {
        contentType(ContentType.Application.Json)
        setBody(request)
      }
      response.bodyOrThrow<DependencyResolveResponse>("resolveDependencies")
    }
  }

  override suspend fun ingestLogs(batch: AgentLogBatch) {
    postGzip("/assigner/v2/log:ingest", batch, "Log ingest", requireAuth = true)
  }

  override suspend fun abort(batch: AgentAbortBatch) {
    postGzip("/assigner/v2/task:abort", batch, "Abort ingest", requireAuth = false)
  }

  private suspend inline fun <reified T : Any> postGzip(path: String, body: T, label: String, requireAuth: Boolean) {
    try {
      val json = mapper.writeValueAsBytes(body)
      val compressed = java.io.ByteArrayOutputStream().use { baos ->
        java.util.zip.GZIPOutputStream(baos).use { it.write(json) }
        baos.toByteArray()
      }
      val resp = client.post("$endpoint$path") {
        header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
        header(HttpHeaders.ContentEncoding, "gzip")
        if (requireAuth) logApiKey?.let { header(HttpHeaders.Authorization, "Bearer $it") }
        setBody(compressed)
        timeout {
          requestTimeoutMillis = 5000
          socketTimeoutMillis = 5000
        }
      }
      if (!resp.status.isSuccess()) {
        log.warn("{} failed: {} {}", label, resp.status, resp.bodyAsText().take(200))
      }
    } catch (e: Exception) {
      log.warn("{} request failed: {}", label, e.message)
    }
  }

  private suspend inline fun <reified T> HttpResponse.bodyOrThrow(operation: String = ""): T {
    if (!status.isSuccess()) {
      val errorBody = bodyAsText()
      val connection = headers["Connection"]
      val server = headers["Server"]
      val contentType = headers[HttpHeaders.ContentType]
      log.warn("Non-success response: status=$status, server=$server, connection=$connection, contentType=$contentType, body='$errorBody'")
      throw AssignerClientException(status, errorBody)
    }
    val result: T = body()
    log.debug("{} response: {}", operation, mapper.writeValueAsString(result))
    return result
  }
}

class AssignerClientException(
  val status: HttpStatusCode,
  errorBody: String
) : Exception("Assigner request failed with status $status: $errorBody")
