package org.jetbrains.ifed.assigner.client

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import org.jetbrains.ifed.common.serialize.jsonMapper
import io.ktor.client.*
import io.ktor.client.call.*
import io.ktor.client.engine.*
import io.ktor.client.engine.cio.*
import io.ktor.client.plugins.*
import io.ktor.client.plugins.api.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.serialization.jackson.*
import org.jetbrains.ifed.assigner.api.http.*
import org.jetbrains.ifed.common.serialize.durationModule
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.cancellation.CancellationException

/**
 * @param auth the auth-session API. When set (together with [tokenProvider]), the provided JBA token is
 *   exchanged for a refreshable ifed session token and that session token authenticates requests
 *   (the IDE embedder path); typically an [AuthAgentClient].
 * @param tokenProvider supplies the bearer credential per request. With [auth] it is the JBA token to
 *   exchange; without [auth] its result is sent to the assigner **as-is** — used by the CLI
 *   `--access-token` / `IFED_ACCESS_TOKEN` and hive agents (GCP API keys / pre-minted tokens), which
 *   must not be exchanged. A null result skips the Authorization header.
 */
class AssignerClient(
  private val endpoint: String,
  private val logApiKey: String? = null,
  private val auth: AuthAgentApi? = null,
  private val tokenProvider: (suspend () -> String?)? = null,
  // Injectable so tests can drive the client with a MockEngine; the plugin config below stays in place.
  engine: HttpClientEngine = CIO.create(),
) : AssignerAgentApi {
  companion object {
    private val log: Logger = LoggerFactory.getLogger(AssignerClient::class.java)
    private val mapper = jsonMapper()
  }

  // Exchanges the provided JBA token for a refreshable ifed session token via [auth]. Null when [auth]
  // is absent (then tokenProvider's result is sent as-is) or no credential was configured at all.
  private val sessionManager =
    if (auth != null && tokenProvider != null) SessionTokenManager(auth, tokenProvider) else null

  private val client = HttpClient(engine) {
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
    val provider = tokenProvider
    if (manager != null || provider != null) {
      install(createClientPlugin("JbfAuth") {
        onRequest { request, _ ->
          // an explicit caller credential wins: two Authorization headers make the gateway reject the key
          if (request.headers.contains(HttpHeaders.Authorization)) return@onRequest
          // a session manager refreshes the token; otherwise tokenProvider's credential goes as-is
          val token = if (manager != null) manager.currentAccessToken() else provider?.invoke()
          token?.let { request.header(HttpHeaders.Authorization, "Bearer $it") }
        }
      })
    }

    engine {
      pipelining = false
    }
  }

  private suspend fun <T> withRetries(operation: suspend () -> T): T =
    retryWithBackoff(onUnauthorized = { sessionManager?.onUnauthorized() }, operation = operation)

  override suspend fun assign(request: AgentTaskRequest): AgentAssignment {
    return withRetries {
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
    return withRetries {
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
    return withRetries {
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
    return withRetries {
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
    // The sink discards the failure by design, so an unreachable endpoint must not fill the console.
    postGzip("/assigner/v2/log:ingest", batch, "Log ingest", requireAuth = true, quiet = true)
  }

  override suspend fun abort(batch: AgentAbortBatch) {
    postGzip("/assigner/v2/task:abort", batch, "Abort ingest", requireAuth = false, quiet = false)
  }

  private val quietFailureReported = AtomicBoolean(false)

  /** A quiet caller's failure is worth saying once; after that it is DEBUG. */
  private fun loud(quiet: Boolean): Boolean = !(quiet && quietFailureReported.getAndSet(true))

  private suspend inline fun <reified T : Any> postGzip(
    path: String,
    body: T,
    label: String,
    requireAuth: Boolean,
    quiet: Boolean,
  ) {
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
        val text = resp.bodyAsText().take(200)
        if (loud(quiet)) log.warn("{} failed: {} {}", label, resp.status, text)
        else log.debug("{} failed: {} {}", label, resp.status, text)
      }
    } catch (e: CancellationException) {
      // Swallowing this would break the caller's cancellation, and a shutdown is not a request failure.
      throw e
    } catch (e: Exception) {
      if (loud(quiet)) log.warn("{} request failed: {}", label, e.message)
      else log.debug("{} request failed: {}", label, e.message)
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

/**
 * The retry budget for one assigner call ran out: [attempts] attempts failed in a row, the last of them
 * kept as the cause. An [IOException] so callers can classify a retried outage as the network condition
 * it is, without sniffing exception shapes.
 */
class AssignerUnavailableException(
  val attempts: Int,
  cause: Throwable,
) : IOException("Assigner unavailable after $attempts attempts: ${describe(cause)}", cause)
