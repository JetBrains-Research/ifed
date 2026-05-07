package org.jetbrains.ifed.assigner.client

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import com.nimbusds.jwt.SignedJWT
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.jetbrains.ifed.assigner.api.http.*
import org.jetbrains.ifed.common.serialize.durationModule
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

class AssignerClient(
  private val endpoint: String,
  private val logApiKey: String? = null,
  private val credential: String? = null,
) : AssignerApi {
  companion object {
    private val log: Logger = LoggerFactory.getLogger(AssignerClient::class.java)
    private val mapper = jsonMapper()
  }

  // Unauthenticated client used only for the proof → session JWT exchange.
  private val tokenClient: HttpClient? = credential?.let {
    HttpClient(CIO) { install(HttpTimeout) { requestTimeoutMillis = 10_000 } }
  }

  private inner class TokenHolder {
    private var sessionJwt: String? = null
    private var expiresAtMs: Long = 0
    private val mutex = Mutex()

    suspend fun getToken(): String = mutex.withLock {
      val now = System.currentTimeMillis()
      if (sessionJwt != null && now < expiresAtMs - 60_000) return@withLock sessionJwt!!
      val resp = tokenClient!!.get("$endpoint/assigner/v1/auth/token") {
        parameter("proof", credential!!)
      }
      check(resp.status.isSuccess()) { "Token fetch failed: ${resp.status}" }
      val token = resp.bodyAsText().trim()
      sessionJwt = token
      expiresAtMs = try {
        SignedJWT.parse(token).jwtClaimsSet.expirationTime?.time
          ?: (now + 3_600_000L)
      } catch (_: Exception) { now + 3_600_000L }
      token
    }
  }

  private val tokenHolder: TokenHolder? = credential?.let { TokenHolder() }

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

    if (tokenHolder != null) {
      val holder = tokenHolder
      install(createClientPlugin("JbfAuth") {
        onRequest { request, _ ->
          request.header(HttpHeaders.Authorization, "Bearer ${holder.getToken()}")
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
