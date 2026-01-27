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
import kotlinx.coroutines.delay
import org.jetbrains.ifed.assigner.api.http.*
import org.jetbrains.ifed.common.serialize.durationModule
import org.slf4j.LoggerFactory
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

class AssignerClient(private val endpoint: String) : AssignerApi {
  private val logger = LoggerFactory.getLogger(AssignerClient::class.java)

  private val client = HttpClient(CIO) {
    install(ContentNegotiation) {
      jackson {
        registerKotlinModule()
        registerModule(durationModule)
        configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
      }
    }

    install(HttpTimeout) {
      requestTimeoutMillis = 3000 // 30-second total request timeout
      connectTimeoutMillis = 5000  // 5-second connection timeout
      socketTimeoutMillis = 10000  // 10 seconds socket timeout
    }

    engine {
      pipelining = true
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
          logger.warn("Connection attempt ${attempt + 1} failed: ${e.message}. Retrying in $currentDelay...")
          delay(currentDelay)
          currentDelay = minOf(currentDelay * 2, maxDelay)
        }
      }
    }

    logger.error("All $maxRetries connection attempts failed")
    throw lastException ?: RuntimeException("Connection failed after $maxRetries attempts")
  }

  override suspend fun assign(request: AgentTaskRequest): AgentAssignment {
    return retryWithBackoff {
      val response = client.post("$endpoint/v2/assigner/task:request") {
        contentType(ContentType.Application.Json)
        setBody(request)
      }
      response.bodyOrThrow()
    }
  }

  override suspend fun propose(proposal: AgentProposal): AgentProposalDecision {
    return retryWithBackoff {
      val response = client.post("$endpoint/v2/assigner/task:propose") {
        contentType(ContentType.Application.Json)
        setBody(proposal)
      }
      response.bodyOrThrow()
    }
  }

  override suspend fun submit(result: AgentSubmission): Boolean {
    return retryWithBackoff {
      val response = client.post("$endpoint/v2/assigner/task:submit") {
        contentType(ContentType.Application.Json)
        setBody(result)
      }
      if (!response.status.isSuccess()) {
        val errorBody = response.bodyAsText()
        throw AssignerClientException(response.status, errorBody)
      }
      true
    }
  }

  private suspend inline fun <reified T> HttpResponse.bodyOrThrow(): T {
    if (!status.isSuccess()) {
      val errorBody = bodyAsText()
      throw AssignerClientException(status, errorBody)
    }
    return body()
  }
}

class AssignerClientException(
  val status: HttpStatusCode,
  val errorBody: String
) : Exception("Assigner request failed with status $status: $errorBody")
