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
import org.jetbrains.ifed.assigner.api.http.AuthAgentApi
import org.jetbrains.ifed.assigner.api.http.SessionTokens
import org.slf4j.Logger
import org.slf4j.LoggerFactory

/**
 * HTTP implementation of [AuthAgentApi] against the auth session endpoints, mirroring [AssignerClient]:
 * a typed Ktor client with JSON content negotiation rather than hand-rolled requests. Throws
 * [AssignerClientException] on a non-2xx response so the caller (SessionTokenManager) can react.
 */
class AuthAgentClient(
  private val endpoint: String,
  private val client: HttpClient = defaultClient(),
) : AuthAgentApi {
  companion object {
    private val log: Logger = LoggerFactory.getLogger(AuthAgentClient::class.java)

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

  override suspend fun createSession(jbaToken: String): SessionTokens =
    exchange("/auth/v1/session:create", jbaToken)

  override suspend fun refreshSession(refreshToken: String): SessionTokens =
    exchange("/auth/v1/session:refresh", refreshToken)

  private suspend fun exchange(path: String, bearer: String): SessionTokens {
    val response = client.post("$endpoint$path") {
      header(HttpHeaders.Authorization, "Bearer $bearer")
    }
    if (!response.status.isSuccess()) {
      val body = response.bodyAsText()
      log.debug("Auth endpoint {} returned {}: {}", path, response.status, body.take(200))
      throw AssignerClientException(response.status, body)
    }
    return response.body()
  }
}
